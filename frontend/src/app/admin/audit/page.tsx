'use client';

import { useRef, useState } from 'react';
import Link from 'next/link';
import { useRouter, useSearchParams } from 'next/navigation';
import LibraryTable from '@/components/admin/LibraryTable';
import MovieShortcuts, { readMovieId } from '@/components/admin/MovieShortcuts';
import useAdminPage from '@/components/admin/useAdminPage';
import {
    App,
    Button,
    Card,
    Empty,
    Input,
    Popconfirm,
    Select,
    Space,
    Alert,
    Tag,
    Tooltip,
    Typography,
} from 'antd';
import {
    CheckCircleOutlined,
    CheckOutlined,
    CloseOutlined,
    DeleteOutlined,
    EditOutlined,
    ExclamationCircleOutlined,
    EyeOutlined,
    PlusOutlined,
    ReloadOutlined,
    StopOutlined,
} from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '@/store/authStore';
import { api, readApiError } from '@/lib/api';
import type { MovieMetadata, ResourceLink } from '@/types';
import AdminMovieModal from '@/components/admin/AdminMovieModal';
import AdminResourceModal from '@/components/admin/AdminResourceModal';

const { Title, Text } = Typography;
const { Option } = Select;
const { Search } = Input;

type AdminResource = ResourceLink & {
    movieTitle?: string;
    uploaderName?: string;
};

export default function ResourceManagementPage() {
    const params = useSearchParams();
    const { t } = useTranslation();
    const movieId = readMovieId(params);
    if (movieId === null) return <Alert type="error" showIcon title={t('filmTools.invalid')}
        action={<Link href="/admin/audit">{t('clearFilters')}</Link>} />;
    return <LibraryPage key={movieId} movieId={movieId} />;
}

function LibraryPage({ movieId }: { movieId?: string }) {
    const { token } = useAuthStore();
    const router = useRouter();
    const { message, modal } = App.useApp();
    const { t } = useTranslation();
    const [page, setPage] = useState(1);
    const [statusFilter, setStatusFilter] = useState<number | undefined>();
    const [linkStatusFilter, setLinkStatusFilter] = useState<string | undefined>();
    const [typeFilter, setTypeFilter] = useState<string | undefined>();
    const [keyword, setKeyword] = useState('');
    const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);
    const [resourceModalOpen, setResourceModalOpen] = useState(false);
    const [editingResource, setEditingResource] = useState<AdminResource | null>(null);
    const [movieModalOpen, setMovieModalOpen] = useState(false);
    const [createdMovie, setCreatedMovie] = useState<MovieMetadata | null>(null);
    const [repairingResourceId, setRepairingResourceId] = useState<number | null>(null);

    const query = new URLSearchParams({ page: String(page), size: '20' });
    if (movieId) query.set('movieId', movieId);
    if (statusFilter !== undefined && statusFilter !== -1) query.set('status', String(statusFilter));
    if (linkStatusFilter) query.set('linkStatus', linkStatusFilter);
    if (typeFilter) query.set('type', typeFilter);
    if (keyword) query.set('keyword', keyword);
    const { records: resources, total, loading, failed, refresh: fetchResources } =
        useAdminPage<AdminResource>('/api/resources/admin/all?' + query, token);
    const resetPage = (next = 1) => { setSelectedRowKeys([]); setPage(next); };
    const scopedMovie = useAdminPage<MovieMetadata>(movieId ? '/api/admin/movies/' + encodeURIComponent(movieId) : '',
        movieId ? token : null, true);
    const target = scopedMovie.records.find(movie => movie?.id === movieId && movie.status !== 'DELETED');
    const operation = useRef(false);
    const [saving, setSaving] = useState(false);
    const perform = async (action: () => Promise<void>) => {
        if (operation.current) return;
        operation.current = true;
        setSaving(true);
        try { await action(); } catch { message.error(t('networkError')); }
        finally { operation.current = false; setSaving(false); }
    };

    const handleAudit = async (id: number, status: number) => {
        const res = await api(`/api/resources/${id}/audit?status=${status}`, {
            method: 'PUT',
            headers: { Authorization: `Bearer ${token}` },
        });
        if (!res.ok) {
            message.error(await readApiError(res, t('operationFailed')));
            return;
        }
        setSelectedRowKeys(keys => keys.filter(key => key !== id));
        message.success(status === 1 ? t('resourceApproved') : t('resourceRejected'));
        fetchResources();
    };

    const handleLinkStatus = async (id: number, status: string) => {
        const res = await api(`/api/resources/admin/${id}/link-status?status=${status}`, {
            method: 'PUT',
            headers: { Authorization: `Bearer ${token}` },
        });
        if (!res.ok) {
            message.error(await readApiError(res, t('operationFailed')));
            return;
        }
        setSelectedRowKeys(keys => keys.filter(key => key !== id));
        message.success(t('linkStatusUpdated'));
        fetchResources();
    };

    const handleDelete = async (id: number) => {
        const res = await api(`/api/resources/admin/${id}`, {
            method: 'DELETE',
            headers: { Authorization: `Bearer ${token}` },
        });
        if (!res.ok) {
            message.error(await readApiError(res, t('resourceDeleteFailed')));
            return;
        }
        setSelectedRowKeys(keys => keys.filter(key => key !== id));
        message.success(t('resourceDeleted'));
        fetchResources();
    };

    const handleRepairInvalid = async (id: number) => {
        setRepairingResourceId(id);
        try {
            const res = await api(`/api/resources/admin/${id}/repair-invalid`, {
                method: 'POST',
                headers: { Authorization: `Bearer ${token}` },
            });
            const data = await res.json().catch(() => ({}));
            if (!res.ok || data.success === false) {
                message.error(data.message || t('repairInvalidResourceFailed'));
                return;
            }
            message.success(data.gyingUpdated
                ? t('repairInvalidResourceDoneWithGying')
                : t('repairInvalidResourceDone'));
            fetchResources();
        } catch {
            message.error(t('networkError'));
        } finally {
            setRepairingResourceId(null);
        }
    };

    const handleBatchAudit = (status: number) => {
        if (!selectedRowKeys.length) {
            message.warning(t('selectResourcesFirst'));
            return;
        }
        const actionText = status === 1 ? t('approve') : t('reject');
        modal.confirm({
            title: t('batchActionTitle', { action: actionText }),
            icon: <ExclamationCircleOutlined />,
            content: t('batchActionContent', { action: actionText, count: selectedRowKeys.length }),
            onOk: () => perform(async () => {
                const res = await api('/api/resources/batch/audit', {
                    method: 'PUT',
                    headers: { Authorization: `Bearer ${token}` },
                    body: JSON.stringify({ ids: selectedRowKeys, status }),
                });
                if (!res.ok) {
                    message.error(await readApiError(res, t('batchOperationFailed')));
                    return;
                }
                message.success(await res.text());
                setSelectedRowKeys([]);
                fetchResources();
            }),
        });
    };

    const handleBatchDelete = () => {
        if (!selectedRowKeys.length) {
            message.warning(t('selectResourcesFirst'));
            return;
        }
        modal.confirm({
            title: t('batchDeleteTitle'),
            icon: <ExclamationCircleOutlined />,
            content: t('batchDeleteContent', { count: selectedRowKeys.length }),
            okText: t('delete'),
            okType: 'danger',
            onOk: () => perform(async () => {
                const res = await api('/api/resources/admin/batch', {
                    method: 'DELETE',
                    headers: { Authorization: `Bearer ${token}` },
                    body: JSON.stringify(selectedRowKeys),
                });
                if (!res.ok) {
                    message.error(await readApiError(res, t('batchDeleteFailed')));
                    return;
                }
                message.success(await res.text());
                setSelectedRowKeys([]);
                fetchResources();
            }),
        });
    };

    const auditStatusTag = (status: number) => {
        if (status === 0) return <Tag color="orange">{t('pending')}</Tag>;
        if (status === 1) return <Tag color="green">{t('approved')}</Tag>;
        if (status === 2) return <Tag color="red">{t('rejected')}</Tag>;
        return <Tag>{t('unknown')}</Tag>;
    };

    const linkStatusTag = (status?: string) => {
        if (status === 'NORMAL') return <Tag color="green">{t('normal')}</Tag>;
        if (status === 'SUSPECTED_INVALID') return <Tag color="orange">{t('suspectedInvalid')}</Tag>;
        if (status === 'INVALID') return <Tag color="red">{t('invalid')}</Tag>;
        return <Tag>{t('unknown')}</Tag>;
    };

    const ellipsisText = (value?: string) => (
        <Tooltip title={value || undefined}>
            <span className="block truncate">{value || '-'}</span>
        </Tooltip>
    );

    const columns: ColumnsType<AdminResource> = [
        {
            title: t('movieTitle'),
            dataIndex: 'movieTitle',
            width: 210,
            fixed: 'left',
            render: (_: string, record) => (
                <div><Tooltip title={record.movieTitle || record.movieId}>
                    <Link href={`/movie/${encodeURIComponent(record.movieId)}`} className="block truncate font-medium text-blue-600 hover:underline">
                        {record.movieTitle || record.movieId}
                    </Link>
                </Tooltip>
                    {!movieId && <MovieShortcuts movieId={record.movieId} from="audit" />}
                </div>
            ),
        },
        {
            title: t('resourceNameColumn'),
            dataIndex: 'name',
            width: 240,
            render: (value: string, record) => (
                <Tooltip title={value || t('resource')}>
                    <Link href={`/movie/${encodeURIComponent(record.movieId)}`} className="block truncate text-blue-600 hover:underline">
                        {value || t('resource')}
                    </Link>
                </Tooltip>
            ),
        },
        {
            title: t('resourceURL'),
            dataIndex: 'url',
            width: 330,
            render: (url: string) => (
                <Tooltip title={url}>
                    <a
                        href={url}
                        target="_blank"
                        rel="noopener noreferrer"
                        className="block truncate text-blue-600 hover:underline"
                    >
                        {url}
                    </a>
                </Tooltip>
            ),
        },
        { title: t('uploader'), dataIndex: 'uploaderName', width: 130, render: (_: string, record) => ellipsisText(record.uploaderName || String(record.uploaderId || '')) },
        {
            title: t('type'),
            dataIndex: 'type',
            width: 100,
            render: (value: string) => <Tag color={value === 'DISK' ? 'green' : value === 'MAGNET' ? 'purple' : 'blue'}>{value}</Tag>,
        },
        { title: t('provider'), dataIndex: 'provider', width: 120, render: ellipsisText },
        { title: t('quality'), dataIndex: 'quality', width: 100, render: ellipsisText },
        { title: t('subtitle'), dataIndex: 'subtitle', width: 110, render: ellipsisText },
        { title: t('fileSize'), dataIndex: 'fileSize', width: 100, render: ellipsisText },
        { title: t('versionNote'), dataIndex: 'versionNote', width: 190, render: ellipsisText },
        { title: t('status'), dataIndex: 'auditStatus', width: 100, render: auditStatusTag },
        { title: t('linkStatus'), dataIndex: 'linkStatus', width: 140, render: linkStatusTag },
        { title: t('reportCount'), dataIndex: 'reportCount', width: 90 },
        {
            title: t('submitted'),
            dataIndex: 'createdAt',
            width: 180,
            render: (date?: string) => date ? new Date(date).toLocaleString() : '-',
        },
        {
            title: t('actions'),
            key: 'actions',
            width: 260,
            fixed: 'right',
            render: (_: unknown, record) => (
                <Space size={2}>
                    <Tooltip title={t('viewDetails')}>
                        <Button type="text" icon={<EyeOutlined />} aria-label={t('viewDetails')} onClick={() => router.push(`/movie/${encodeURIComponent(record.movieId)}`)} />
                    </Tooltip>
                    <Tooltip title={t('editResource')}>
                        <Button
                            type="text"
                            icon={<EditOutlined />}
                            aria-label={t('editResource')}
                            onClick={() => {
                                setEditingResource(record);
                                setCreatedMovie(null);
                                setResourceModalOpen(true);
                            }}
                        />
                    </Tooltip>
                    {record.auditStatus === 0 && (
                        <>
                            <Tooltip title={t('approve')}>
                                <Button type="text" icon={<CheckOutlined />} aria-label={t('approve')} onClick={() => perform(() => handleAudit(record.id, 1))} />
                            </Tooltip>
                            <Tooltip title={t('reject')}>
                                <Button type="text" danger icon={<CloseOutlined />} aria-label={t('reject')} onClick={() => perform(() => handleAudit(record.id, 2))} />
                            </Tooltip>
                        </>
                    )}
                    <Tooltip title={t('markNormal')}>
                        <Button
                            type="text"
                            icon={<CheckCircleOutlined />}
                            disabled={record.linkStatus === 'NORMAL'} aria-label={t('markNormal')}
                            onClick={() => perform(() => handleLinkStatus(record.id, 'NORMAL'))}
                        />
                    </Tooltip>
                    <Tooltip title={t('markInvalid')}>
                        <Button
                            type="text"
                            danger
                            icon={<StopOutlined />}
                            disabled={record.linkStatus === 'INVALID'} aria-label={t('markInvalid')}
                            onClick={() => perform(() => handleLinkStatus(record.id, 'INVALID'))}
                        />
                    </Tooltip>
                    {(record.linkStatus === 'INVALID' || record.linkStatus === 'SUSPECTED_INVALID') && (
                        <Tooltip title={t('repairInvalidResource')}>
                            <Button
                                type="text"
                                icon={<ReloadOutlined />}
                                aria-label={t('repairInvalidResource')}
                                loading={repairingResourceId === record.id}
                                disabled={repairingResourceId !== null && repairingResourceId !== record.id}
                                onClick={() => perform(() => handleRepairInvalid(record.id))}
                            />
                        </Tooltip>
                    )}
                    <Popconfirm
                        title={t('deleteResourceTitle')}
                        description={t('deleteResourceDescription')}
                        onConfirm={() => perform(() => handleDelete(record.id))}
                        okText={t('delete')}
                        cancelText={t('cancel')}
                        okType="danger"
                    >
                        <Tooltip title={t('delete')}>
                            <Button type="text" danger icon={<DeleteOutlined />} aria-label={t('delete')} />
                        </Tooltip>
                    </Popconfirm>
                </Space>
            ),
        },
    ];


    return (
        <div className="min-h-screen bg-[#f5f7fa] dark:bg-black">
            <div className="container mx-auto px-4 py-8 lg:px-8">
                <Card>
                    <div className="mb-5 flex flex-col gap-4 md:flex-row md:items-center md:justify-between">
                        <div>
                            <Title level={2} className="!mb-1">{t('resourceManagement')}</Title>
                            <Text type="secondary">{t('resourceManagementHint')}</Text>
                        </div>
                        <Space wrap>
                            <Button icon={<ReloadOutlined />} onClick={() => { fetchResources(); if (movieId) scopedMovie.refresh(); }} loading={loading}>{t('refresh')}</Button>
                            <Button
                                type="primary"
                                icon={<PlusOutlined />}
                                disabled={!!movieId && !target}
                                onClick={() => {
                                    setEditingResource(null);
                                    setCreatedMovie(target ?? null);
                                    setResourceModalOpen(true);
                                }}
                            >
                                {t('createResource')}
                            </Button>
                        </Space>
                    </div>

                    {movieId && <div className="mb-4 flex flex-wrap items-center gap-x-4 rounded-xl bg-[var(--soft)] px-3 py-2">
                        <strong className="break-all">{target?.titleCn || target?.titleEn} · {movieId}</strong>
                        <MovieShortcuts movieId={movieId} from="audit" />
                        <Link className="text-sm text-[var(--accent)]" href="/admin/audit">{t('filmTools.allResources')}</Link>
                        {!target && !scopedMovie.loading && <span role="alert">{t('filmTools.unavailable')}</span>}
                    </div>}
                    <div className="mb-4 grid grid-cols-1 gap-2 sm:flex sm:flex-wrap sm:items-center">
                        <Select
                            placeholder={t('filterByStatus')}
                            className="w-full sm:!w-[150px]"
                            allowClear
                            value={statusFilter}
                            onChange={(value) => {
                                setStatusFilter(value);
                                resetPage();
                            }}
                        >
                            <Option value={-1}>{t('all')}</Option>
                            <Option value={0}>{t('pending')}</Option>
                            <Option value={1}>{t('approved')}</Option>
                            <Option value={2}>{t('rejected')}</Option>
                        </Select>
                        <Select
                            placeholder={t('linkStatus')}
                            className="w-full sm:!w-[180px]"
                            allowClear
                            value={linkStatusFilter}
                            onChange={(value) => {
                                setLinkStatusFilter(value);
                                resetPage();
                            }}
                        >
                            <Option value="NORMAL">{t('normal')}</Option>
                            <Option value="SUSPECTED_INVALID">{t('suspectedInvalid')}</Option>
                            <Option value="INVALID">{t('invalid')}</Option>
                        </Select>
                        <Select
                            placeholder={t('filterByResourceType')}
                            className="w-full sm:!w-[160px]"
                            allowClear
                            value={typeFilter}
                            onChange={(value) => {
                                setTypeFilter(value);
                                resetPage();
                            }}
                        >
                            <Option value="DISK">{t('resourceTypeDisk')}</Option>
                            <Option value="MAGNET">{t('resourceTypeMagnet')}</Option>
                            <Option value="TORRENT">{t('resourceTypeTorrent')}</Option>
                            <Option value="ONLINE">{t('resourceTypeOnline')}</Option>
                        </Select>
                        <Search
                            key={keyword}
                            defaultValue={keyword}
                            aria-label={t('searchResources')}
                            placeholder={t('searchResources')}
                            onSearch={(value) => {
                                setKeyword(value.trim());
                                resetPage();
                            }}
                            className="w-full sm:!w-[360px]"
                            allowClear
                            enterButton
                        />

                        {(keyword || statusFilter !== undefined || typeFilter || linkStatusFilter) &&
                            <Button onClick={() => {
                                setKeyword(''); setTypeFilter(undefined); setStatusFilter(undefined);
                                setLinkStatusFilter(undefined); resetPage();
                            }}>{t('clearFilters')}</Button>}
                        {selectedRowKeys.length > 0 && !loading && !failed && (
                            <>
                                <Text type="secondary">{t('selectedCount', { count: selectedRowKeys.length })}</Text>
                                <Button onClick={() => setSelectedRowKeys([])}>{t('clearSelection')}</Button>
                                <Button type="primary" disabled={saving} onClick={() => handleBatchAudit(1)}>{t('batchApprove')}</Button>
                                <Button disabled={saving} onClick={() => handleBatchAudit(2)}>{t('batchReject')}</Button>
                                <Button disabled={saving} danger onClick={handleBatchDelete}>{t('batchDelete')}</Button>
                            </>
                        )}
                    </div>

                    <LibraryTable<AdminResource>
                        highlights={['movieTitle', 'name', 'provider', 'auditStatus', 'linkStatus']}
                        error={failed ? t('resourcesLoadFailed') : undefined} retry={fetchResources}
                        rowSelection={{ selectedRowKeys, onChange: setSelectedRowKeys }}
                        columns={columns}
                        dataSource={resources}
                        rowKey="id"
                        loading={loading || saving}
                        scroll={{ x: 2600 }}
                        locale={{ emptyText: <Empty description={t('noResources')} /> }}
                        onRow={(record) => ({
                            onDoubleClick: event => { if (!(event.target as Element).closest("a, button, label, input")) router.push(`/movie/${encodeURIComponent(record.movieId)}`); },
                        })}
                        pagination={{
                            current: page,
                            pageSize: 20,
                            total,
                            showSizeChanger: false,
                            onChange: next => resetPage(next),
                            showTotal: (count) => t('totalResources', { count }),
                        }}
                    />
                </Card>
            </div>

            <AdminResourceModal
                open={resourceModalOpen}
                resource={editingResource}
                token={token || ''}
                createdMovie={createdMovie}
                onCreateMovie={() => setMovieModalOpen(true)}
                onCancel={() => setResourceModalOpen(false)}
                onSaved={() => {
                    setResourceModalOpen(false);
                    fetchResources();
                }}
            />
            <AdminMovieModal
                open={movieModalOpen}
                movie={null}
                token={token || ''}
                onCancel={() => setMovieModalOpen(false)}
                onSaved={(movie) => {
                    setCreatedMovie(movie);
                    setMovieModalOpen(false);
                }}
            />
        </div>
    );
}
