'use client';

import LibraryTable from '@/components/admin/LibraryTable';
import useAdminPage from '@/components/admin/useAdminPage';

import { useRef, useState } from 'react';
import { App, Button, Card, Input, Select, Space, Tag, Typography } from 'antd';
import { ReloadOutlined } from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '@/store/authStore';
import { api } from '@/lib/api';

const { Title } = Typography;
const { Search } = Input;
const { Option } = Select;

interface AdminComment {
    id: number;
    relateId: string;
    userId?: number;
    nickname?: string;
    content: string;
    status: number;
    upvotes: number;
    parentId: number;
    createdAt: string;
}

export default function CommentManagementPage() {
    const { token } = useAuthStore();
    const { message } = App.useApp();
    const { t } = useTranslation();
    const [page, setPage] = useState(1);
    const [statusFilter, setStatusFilter] = useState<number | undefined>();
    const [typeFilter, setTypeFilter] = useState<string | undefined>();
    const [relateId, setRelateId] = useState('');
    const [keyword, setKeyword] = useState('');
    const operation = useRef(false);
    const [savingId, setSavingId] = useState<number>();

    const query = new URLSearchParams({
        page: String(page),
        size: '20',
    });
    if (statusFilter !== undefined) query.set('status', String(statusFilter));
    if (typeFilter) query.set('type', typeFilter);
    if (relateId) query.set('relateId', relateId);
    if (keyword) query.set('keyword', keyword);
    const { records: comments, total, loading, failed, refresh: fetchComments } = useAdminPage<AdminComment>(
        '/api/admin/comments?' + query, token);

    const updateStatus = async (id: number, status: number) => {
        if (operation.current) return;
        operation.current = true;
        setSavingId(id);
        try {
            const res = await api(`/api/admin/comments/${id}/status?status=${status}`, {
                method: 'PUT',
                headers: {
                    Authorization: `Bearer ${token}`,
                },
            });
            if (res.ok) {
                message.success(t('commentStatusUpdated'));
                fetchComments();
            } else {
                message.error(t('operationFailed'));
            }
        } catch {
            message.error(t('networkError'));
        } finally {
            operation.current = false;
            setSavingId(undefined);
        }
    };

    const getStatusTag = (status: number) => {
        switch (status) {
            case 0: return <Tag color="orange">{t('pending')}</Tag>;
            case 1: return <Tag color="green">{t('published')}</Tag>;
            case 2: return <Tag color="red">{t('hidden')}</Tag>;
            default: return <Tag>{t('unknown')}</Tag>;
        }
    };

    const columns: ColumnsType<AdminComment> = [
        { title: t('id'), dataIndex: 'id', key: 'id', width: 80 },
        {
            title: t('relateId'),
            dataIndex: 'relateId',
            key: 'relateId',
            width: 180,
            render: (value: string) => value === 'message-board' ? <a href="/messages" className="hover:underline">{t('messageBoard')}</a> : <a href={`/movie/${encodeURIComponent(value)}#comments`} className="text-blue-600 hover:underline">{value}</a>,
        },
        { title: t('messageType'), dataIndex: 'type', key: 'type', width: 150, render: (value?: string) => value ? ({ GENERAL: t('messageTypeGeneral'), OTHER: t('messageTypeOther'), REQUEST: t('messageTypeRequest'), INVALID_RESOURCE: t('messageTypeInvalidResource'), SUGGESTION: t('messageTypeSuggestion') }[value] || value) : '-' },
        { title: t('nickname'), dataIndex: 'nickname', key: 'nickname', width: 140 },
        {
            title: t('commentContent'),
            dataIndex: 'content',
            key: 'content',
            render: value => <span className="whitespace-pre-wrap">{value}</span>,
        },
        {
            title: t('status'),
            dataIndex: 'status',
            key: 'status',
            width: 110,
            render: getStatusTag,
        },
        { title: t('score'), dataIndex: 'upvotes', key: 'upvotes', width: 90 },
        {
            title: t('createdAt'),
            dataIndex: 'createdAt',
            key: 'createdAt',
            width: 180,
            render: (date: string) => date ? new Date(date).toLocaleString() : '-',
        },
        {
            title: t('actions'),
            key: 'actions',
            width: 160,
            render: (_: unknown, record) => (
                <Space wrap>
                    {record.status !== 1 && <Button size="small" disabled={savingId !== undefined} onClick={() => updateStatus(record.id, 1)}>{t('restore')}</Button>}
                    {record.status !== 2 && <Button size="small" danger disabled={savingId !== undefined} onClick={() => updateStatus(record.id, 2)}>{t('hide')}</Button>}
                </Space>
            ),
        },
    ];

    return (
        <div className="container mx-auto px-4 py-8">
            <Card>
                <div className="mb-5 flex flex-wrap items-center justify-between gap-3">
                    <Title level={1} className="!m-0">{t('commentManagement')}</Title>
                    <Button icon={<ReloadOutlined />} loading={loading} onClick={fetchComments}>{t('refresh')}</Button>
                </div>
                <div data-admin-filters role="group" aria-label={t('filters')}>
                    <Search
                        key={'text-' + keyword}
                        defaultValue={keyword}
                        placeholder={t('searchComments')}
                        aria-label={t('searchComments')}
                        allowClear
                        enterButton
                        onSearch={value => { setKeyword(value.trim()); setPage(1); }}
                    />
                    <Search
                        key={'id-' + relateId}
                        defaultValue={relateId}
                        placeholder={t('filterByRelateId')}
                        aria-label={t('filterByRelateId')}
                        allowClear
                        onSearch={value => { setRelateId(value.trim()); setPage(1); }}
                    />
                    <Select aria-label={t('filterByStatus')} placeholder={t('filterByStatus')}
                        allowClear value={statusFilter} onChange={value => { setStatusFilter(value); setPage(1); }}>
                        <Option value={0}>{t('pending')}</Option>
                        <Option value={1}>{t('published')}</Option>
                        <Option value={2}>{t('hidden')}</Option>
                    </Select>
                    <Select aria-label={t('filterByMessageType')} placeholder={t('messageType')}
                        allowClear value={typeFilter} onChange={value => { setTypeFilter(value); setPage(1); }}>
                        <Option value="OTHER">{t('messageTypeOther')}</Option>
                        <Option value="REQUEST">{t('messageTypeRequest')}</Option>
                        <Option value="INVALID_RESOURCE">{t('messageTypeInvalidResource')}</Option>
                        <Option value="SUGGESTION">{t('messageTypeSuggestion')}</Option>
                        <Option value="GENERAL">{t('messageTypeGeneral')}</Option>
                    </Select>
                    {(keyword || relateId || typeFilter || statusFilter !== undefined) && <Button onClick={() => {
                        setKeyword(''); setRelateId(''); setTypeFilter(undefined); setStatusFilter(undefined); setPage(1);
                    }}>{t('clearFilters')}</Button>}
                </div>
                <LibraryTable<AdminComment>
                    highlights={['content', 'nickname', 'relateId', 'type', 'status']}
                    primaryFields={{ content: '32%', nickname: '12%', relateId: '13%', type: '13%', status: '12%', actions: '18%' }}
                    error={failed ? t('commentsLoadFailed') : undefined} retry={fetchComments}
                    scroll={{ x: 1260 }}
                    columns={columns}
                    dataSource={comments}
                    rowKey="id"
                    loading={loading || savingId !== undefined}
                    pagination={{
                        current: page,
                        pageSize: 20, showSizeChanger: false,
                        total,
                        onChange: setPage,
                    }}
                />
            </Card>
        </div>
    );
}
