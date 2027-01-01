'use client';

import MovieShortcuts from '@/components/admin/MovieShortcuts';
import LibraryTable from '@/components/admin/LibraryTable';
import { LinkStatusTag, ResourceFilters } from '@/components/admin/ResourceFilters';
import useAdminPage from '@/components/admin/useAdminPage';

import { useRef, useState } from 'react';
import Link from 'next/link';
import { App, Button, Card, Empty, Input, Select, Space, Tag, Typography } from 'antd';
import { CheckCircleOutlined, CloseCircleOutlined, ExclamationCircleOutlined, ReloadOutlined } from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import { api, readApiError } from '@/lib/api';
import { useAuthStore } from '@/store/authStore';
import type { ResourceReport } from '@/types';

const { Title, Text } = Typography;
const { Option } = Select;

export default function ResourceReportsPage() {
    const { token } = useAuthStore();
    const { message } = App.useApp();
    const { t } = useTranslation();
    const updating = useRef(false);
    const [saving, setSaving] = useState<{ id: number; status: string }>();
    const [page, setPage] = useState(1);
    const [keyword, setKeyword] = useState('');
    const [status, setStatus] = useState<string | undefined>('PENDING');
    const [filters, setFilters] = useState<ResourceFilters>({});

    const query = new URLSearchParams({ page: String(page), size: '20' });
    if (keyword.trim()) query.set('keyword', keyword.trim());
    if (status) query.set('status', status);
    if (filters.linkStatus) query.set('linkStatus', filters.linkStatus);
    if (filters.provider) query.set('provider', filters.provider);
    const { records: reports, total, loading, failed, refresh: fetchReports } = useAdminPage<ResourceReport>(
        '/api/admin/resource-reports?' + query, token);

    const updateStatus = async (id: number, nextStatus: string) => {
        if (!token || updating.current) return;
        updating.current = true;
        setSaving({ id, status: nextStatus });
        try {
            const res = await api(`/api/admin/resource-reports/${id}/status?status=${nextStatus}`, {
                method: 'PUT',
                headers: { Authorization: `Bearer ${token}` },
            });
            if (!res.ok) {
                message.error(await readApiError(res, t('operationFailed')));
                return;
            }
            message.success(t('reportStatusUpdated'));
            fetchReports();
        } catch {
            message.error(t('networkError'));
        } finally {
            updating.current = false;
            setSaving(undefined);
        }
    };

    const statusTag = (value?: string) => {
        switch (value) {
            case 'PENDING': return <Tag color="orange">{t('adminTools.pendingReport')}</Tag>;
            case 'HANDLED': return <Tag color="green">{t('handled')}</Tag>;
            case 'FALSE_REPORT': return <Tag>{t('falseReport')}</Tag>;
            default: return <Tag>{value || t('unknown')}</Tag>;
        }
    };

    const columns: ColumnsType<ResourceReport> = [
        {
            title: t('movieTitle'),
            dataIndex: 'movieTitle',
            key: 'movieTitle',
            width: 180,
            render: (_: string, record) => record.movieId ? (
                <div><Link href={'/movie/' + encodeURIComponent(record.movieId)} className="text-blue-500 hover:underline">
                    {record.movieTitle || record.movieId}
                </Link><MovieShortcuts movieId={record.movieId} from="source" /></div>
            ) : '-',
        },
        {
            title: t('resourceURL'),
            dataIndex: 'url',
            key: 'url',
            ellipsis: true,
            render: (value: string) => value ? (
                <a href={value} target="_blank" rel="noopener noreferrer" className="text-blue-500 hover:underline">
                    {value}
                </a>
            ) : '-',
        },
        {
            title: t('resourceNameColumn'),
            dataIndex: 'resourceName',
            key: 'resourceName',
            ellipsis: true,
            render: (value: string) => value || t('resource'),
        },
        {
            title: t('provider'),
            dataIndex: 'provider',
            width: 110,
            render: (value?: string) => value || '—',
        },
        {
            title: t('reporter'),
            dataIndex: 'reporterName',
            key: 'reporterName',
            width: 120,
            render: (value: string) => value || '-',
        },
        {
            title: t('uploader'),
            dataIndex: 'uploaderName',
            key: 'uploaderName',
            width: 120,
            render: (value: string) => value || '-',
        },
        {
            title: t('reportReason'),
            dataIndex: 'reason',
            key: 'reason',
            ellipsis: true,
            render: (value: string) => value || t('noReason'),
        },
        {
            title: t('linkStatus'),
            dataIndex: 'linkStatus',
            key: 'linkStatus',
            width: 140,
            render: value => <LinkStatusTag value={value} />,
        },
        {
            title: t('adminTools.reportStatus'),
            dataIndex: 'status',
            key: 'status',
            width: 120,
            render: statusTag,
        },
        {
            title: t('createdAt'),
            dataIndex: 'createdAt',
            key: 'createdAt',
            width: 180,
            render: (value: string) => value ? new Date(value).toLocaleString() : '-',
        },
        {
            title: t('actions'),
            key: 'actions',
            width: 220,
            fixed: 'right',
            render: (_: unknown, record) => (
                <Space size={6} wrap>
                    <Button size="small" icon={<CheckCircleOutlined />}
                        disabled={!!saving || record.status === 'HANDLED'}
                        loading={saving?.id === record.id && saving.status === 'HANDLED'}
                        onClick={() => updateStatus(record.id, 'HANDLED')}>
                        {t('handled')}
                    </Button>
                    <Button size="small" icon={<CloseCircleOutlined />}
                        disabled={!!saving || record.status === 'FALSE_REPORT'}
                        loading={saving?.id === record.id && saving.status === 'FALSE_REPORT'}
                        onClick={() => updateStatus(record.id, 'FALSE_REPORT')}>
                        {t('falseReport')}
                    </Button>
                    <Button danger size="small" icon={<ExclamationCircleOutlined />}
                        disabled={!!saving || (record.status === 'HANDLED' && record.linkStatus === 'INVALID')}
                        loading={saving?.id === record.id && saving.status === 'INVALID'}
                        onClick={() => updateStatus(record.id, 'INVALID')}>
                        {t('markInvalid')}
                    </Button>
                </Space>
            ),
        },
    ];

    return (
        <div className="min-h-screen bg-[#f5f7fa] dark:bg-black">
            <div className="container mx-auto px-4 lg:px-8 py-8">
                <Card>
                    <div className="mb-5 flex flex-wrap items-start justify-between gap-3">
                        <div>
                            <Title level={1} className="!mb-1">{t('resourceReports')}</Title>
                            <Text type="secondary">{t('resourceReportsHint')}</Text>
                        </div>
                        <Button icon={<ReloadOutlined />} loading={loading} onClick={fetchReports}>{t('refresh')}</Button>
                    </div>
                    <div data-admin-filters role="group" aria-label={t('filters')}>
                        <Input.Search
                            key={keyword}
                            defaultValue={keyword}
                            placeholder={t('searchReports')}
                            aria-label={t('searchReports')}
                            allowClear
                            enterButton
                            onSearch={value => { setKeyword(value.trim()); setPage(1); }}
                        />
                        <Select aria-label={t('adminTools.reportStatus')} placeholder={t('adminTools.reportStatus')}
                            allowClear value={status} onChange={value => { setStatus(value); setPage(1); }}>
                            <Option value="PENDING">{t('adminTools.pendingReport')}</Option>
                            <Option value="HANDLED">{t('handled')}</Option>
                            <Option value="FALSE_REPORT">{t('falseReport')}</Option>
                        </Select>
                        <ResourceFilters value={filters} onChange={next => { setFilters(next); setPage(1); }} />
                        {(keyword || status || filters.provider || filters.linkStatus) && <Button onClick={() => {
                            setKeyword(''); setStatus(undefined); setFilters({}); setPage(1);
                        }}>{t('clearFilters')}</Button>}
                    </div>

                    <LibraryTable<ResourceReport>
                        highlights={['movieTitle', 'resourceName', 'reason', 'provider', 'linkStatus', 'status']}
                        primaryFields={{ movieTitle: '20%', resourceName: '15%', reason: '17%', provider: '9%', linkStatus: '10%', status: '10%', actions: '19%' }}
                        error={failed ? t('reportsLoadFailed') : undefined} retry={fetchReports}
                        columns={columns}
                        dataSource={reports}
                        rowKey="id"
                        loading={loading}
                        scroll={{ x: 1750 }}
                        locale={{ emptyText: <Empty description={t('noReports')} /> }}
                        pagination={{
                            current: page,
                            pageSize: 20, showSizeChanger: false,
                            total,
                            onChange: setPage,
                            showTotal: (count) => t('totalReports', { count }),
                        }}
                    />
                </Card>
            </div>
        </div>
    );
}
