'use client';

import LibraryTable from '@/components/admin/LibraryTable';
import useAdminPage from '@/components/admin/useAdminPage';

import { useState, useSyncExternalStore } from 'react';
import { App, Button, Card, Form, Input, Modal, Select, Space, Tag, Typography } from 'antd';
import { PlusOutlined, ReloadOutlined } from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '@/store/authStore';
import { api, readApiError } from '@/lib/api';

const { Title } = Typography;
const { Option } = Select;
const { Search } = Input;
const subscribeHydration = () => () => {};
const clientHydration = () => true;
const serverHydration = () => false;
interface CreateUserValues { username: string; email: string; password: string; confirm: string; role: 'USER' | 'PUBLISHER'; }
interface EditUserValues { username: string; nickname?: string; email: string; role: string; }
interface ResetPasswordValues { password: string; confirm: string; }

interface User {
    id: number;
    username: string;
    nickname?: string;
    email: string;
    role: string;
    enabled: boolean;
    createdAt: string;
}

export default function UserManagementPage() {
    const { user, token } = useAuthStore();
    const { message } = App.useApp();
    const { t } = useTranslation();
    const mounted = useSyncExternalStore(subscribeHydration, clientHydration, serverHydration);
    const [createOpen, setCreateOpen] = useState(false);
    const [creating, setCreating] = useState(false);
    const [createForm] = Form.useForm<CreateUserValues>();
    const [page, setPage] = useState(1);
    const [updating, setUpdating] = useState<number | null>(null);
    const [keyword, setKeyword] = useState('');
    const [roleFilter, setRoleFilter] = useState<string | undefined>();
    const [enabledFilter, setEnabledFilter] = useState<boolean | undefined>();
    const [editTarget, setEditTarget] = useState<User | null>(null);
    const [savingEdit, setSavingEdit] = useState(false);
    const [editForm] = Form.useForm<EditUserValues>();
    const [resetTarget, setResetTarget] = useState<User | null>(null);
    const [resettingPassword, setResettingPassword] = useState(false);
    const [resetForm] = Form.useForm<ResetPasswordValues>();

    const query = new URLSearchParams({
        page: String(page),
        size: '20',
    });
    if (keyword) query.set('keyword', keyword);
    if (roleFilter) query.set('role', roleFilter);
    if (enabledFilter !== undefined) query.set('enabled', String(enabledFilter));

    const { records: users, total, loading, failed, refresh: fetchUsers } = useAdminPage<User>(
        '/api/admin/users?' + query, token);

    const handleRoleChange = async (userId: number, newRole: string) => {
        setUpdating(userId);
        try {
            const res = await api(`/api/admin/users/${userId}/role`, {
                method: 'PUT',
                headers: {
                    Authorization: `Bearer ${token}`,
                    'Content-Type': 'application/json',
                },
                body: JSON.stringify({ role: newRole }),
            });

            if (res.ok) {
                message.success(t('userRoleUpdated'));
                fetchUsers();
            } else {
                const msg = await res.text();
                message.error(msg || t('roleUpdateFailed'));
            }
        } catch {
            message.error(t('networkError'));
        } finally {
            setUpdating(null);
        }
    };

    const handleEnabledChange = async (userId: number, enabled: boolean) => {
        setUpdating(userId);
        try {
            const res = await api(`/api/admin/users/${userId}/enabled?enabled=${enabled}`, {
                method: 'PUT',
                headers: {
                    Authorization: `Bearer ${token}`,
                },
            });
            if (res.ok) {
                message.success(t('userStatusUpdated'));
                fetchUsers();
            } else {
                const msg = await res.text();
                message.error(msg || t('operationFailed'));
            }
        } catch {
            message.error(t('networkError'));
        } finally {
            setUpdating(null);
        }
    };

    const createUser = async (values: CreateUserValues) => {
        if (creating) return;
        setCreating(true);
        try {
            const response = await api('/api/admin/users', {
                method: 'POST', body: JSON.stringify({ username: values.username.trim(), email: values.email.trim(), password: values.password, role: values.role }),
            });
            if (!response.ok) { message.error(await readApiError(response, t('adminTools.createFailed'))); return; }
            message.success(t('adminTools.created'));
            createForm.resetFields(); setCreateOpen(false);
            fetchUsers();
        } catch { message.error(t('adminTools.checkCreate')); }
        finally { setCreating(false); }
    };
    const openEdit = (record: User) => {
        setEditTarget(record);
        editForm.setFieldsValue({ username: record.username, nickname: record.nickname || record.username, email: record.email, role: record.role });
    };

    const submitEdit = async (values: EditUserValues) => {
        if (!editTarget || savingEdit) return;
        setSavingEdit(true);
        try {
            const res = await api(`/api/admin/users/${editTarget.id}`, {
                method: 'PUT',
                headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
                body: JSON.stringify({ username: values.username.trim(), nickname: (values.nickname || '').trim(), email: values.email.trim(), role: values.role }),
            });
            if (!res.ok) { message.error(await readApiError(res, t('editUserFailed'))); return; }
            message.success(t('userUpdated'));
            editForm.resetFields();
            setEditTarget(null);
            fetchUsers();
        } catch { message.error(t('networkError')); }
        finally { setSavingEdit(false); }
    };

    const openReset = (record: User) => {
        setResetTarget(record);
        resetForm.resetFields();
    };

    const submitReset = async (values: ResetPasswordValues) => {
        if (!resetTarget || resettingPassword) return;
        setResettingPassword(true);
        try {
            const res = await api(`/api/admin/users/${resetTarget.id}/password`, {
                method: 'PUT',
                headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
                body: JSON.stringify({ password: values.password }),
            });
            if (!res.ok) { message.error(await readApiError(res, t('resetPasswordFailed'))); return; }
            message.success(resetTarget.id === user?.id ? t('passwordResetSelf') : t('passwordResetSuccess'));
            resetForm.resetFields();
            setResetTarget(null);
        } catch { message.error(t('networkError')); }
        finally { setResettingPassword(false); }
    };

    const getRoleColor = (role: string) => {
        switch (role) {
            case 'ADMIN': return 'red';
            case 'PUBLISHER': return 'blue';
            case 'USER': return 'default';
            default: return 'default';
        }
    };

    const columns: ColumnsType<User> = [
        { title: t('id'), dataIndex: 'id', key: 'id', width: 80 },
        { title: t('username'), dataIndex: 'username', key: 'username' },
        { title: t('nickname'), dataIndex: 'nickname', key: 'nickname', render: (nickname: string, record: User) => nickname || record.username },
        { title: t('email'), dataIndex: 'email', key: 'email' },
        {
            title: t('currentRole'),
            dataIndex: 'role',
            key: 'currentRole',
            render: (role: string) => <Tag color={getRoleColor(role)}>{role}</Tag>,
        },
        {
            title: t('status'),
            dataIndex: 'enabled',
            key: 'enabled',
            render: (enabled: boolean) => (
                <Tag color={enabled ? 'green' : 'red'}>{enabled ? t('enabled') : t('disabled')}</Tag>
            ),
        },
        {
            title: t('changeRole'),
            key: 'roleAction',
            width: 180,
            render: (_: unknown, record: User) => (
                <Select
                    value={record.role}
                    aria-label={t('changeRole')}
                    onChange={(value) => handleRoleChange(record.id, value)}
                    loading={updating === record.id}
                    disabled={updating !== null || record.id === user?.id}
                    style={{ width: 150 }}
                >
                    <Option value="USER">USER</Option>
                    <Option value="PUBLISHER">PUBLISHER</Option>
                </Select>
            ),
        },
        {
            title: t('actions'),
            key: 'actions',
            width: 250,
            render: (_: unknown, record: User) => (
                <Space size="small" wrap>
                    <Button size="small" onClick={() => openEdit(record)}>{t('edit')}</Button>
                    <Button size="small" onClick={() => openReset(record)}>{t('resetPassword')}</Button>
                    <Button
                        size="small"
                        danger={record.enabled}
                        disabled={updating !== null || record.id === user?.id}
                        loading={updating === record.id}
                        onClick={() => handleEnabledChange(record.id, !record.enabled)}
                    >
                        {record.enabled ? t('disable') : t('enable')}
                    </Button>
                </Space>
            ),
        },
        {
            title: t('createdAt'),
            dataIndex: 'createdAt',
            key: 'createdAt',
            render: (date: string) => date ? new Date(date).toLocaleString() : '-',
        },
    ];

    if (!mounted) return <div className="p-8" aria-busy="true">{t('loading')}</div>;

    return (
        <div className="container mx-auto px-4 py-8">
            <Card>
                <div className="mb-5 flex flex-wrap items-start justify-between gap-3">
                    <div className="max-w-2xl">
                        <Title level={1} className="!mb-1">{t('userManagement')}</Title>
                        <Typography.Text type="secondary">{t('userManagementHint')}</Typography.Text>
                    </div>
                    <Space wrap>
                        <Button icon={<ReloadOutlined />} loading={loading} onClick={fetchUsers}>{t('refresh')}</Button>
                        <Button type="primary" icon={<PlusOutlined />} onClick={() => {
                            createForm.resetFields(); setCreateOpen(true);
                        }}>{t('adminTools.newUser')}</Button>
                    </Space>
                </div>
                <div data-admin-filters role="group" aria-label={t('filters')}>
                    <Search
                        key={keyword}
                        defaultValue={keyword}
                        placeholder={t('searchUsers')}
                        aria-label={t('searchUsers')}
                        allowClear
                        enterButton
                        onSearch={value => { setKeyword(value.trim()); setPage(1); }}
                    />
                    <Select aria-label={t('filterByRole')} placeholder={t('filterByRole')}
                        allowClear value={roleFilter} onChange={value => { setRoleFilter(value); setPage(1); }}>
                        <Option value="USER">USER</Option>
                        <Option value="PUBLISHER">PUBLISHER</Option>
                        <Option value="ADMIN">ADMIN</Option>
                    </Select>
                    <Select aria-label={t('filterByEnabled')} placeholder={t('filterByEnabled')}
                        allowClear value={enabledFilter} onChange={value => { setEnabledFilter(value); setPage(1); }}>
                        <Option value={true}>{t('enabled')}</Option>
                        <Option value={false}>{t('disabled')}</Option>
                    </Select>
                    {(keyword || roleFilter || enabledFilter !== undefined) && <Button onClick={() => {
                        setKeyword(''); setRoleFilter(undefined); setEnabledFilter(undefined); setPage(1);
                    }}>{t('clearFilters')}</Button>}
                </div>

                <LibraryTable<User>
                    highlights={['username', 'nickname', 'role', 'enabled']}
                    primaryFields={{ username: '16%', nickname: '14%', email: '22%', role: '13%', enabled: '10%', actions: '25%' }}
                    error={failed ? t('usersLoadFailed') : undefined} retry={fetchUsers}
                    scroll={{ x: 1260 }}
                    columns={columns}
                    dataSource={users}
                    rowKey="id"
                    loading={loading}
                    pagination={{
                        current: page,
                        pageSize: 20, showSizeChanger: false,
                        total,
                        onChange: setPage,
                        showTotal: (totalCount) => t('totalUsers', { count: totalCount }),
                    }}
                />
            </Card>
            <Modal title={t('adminTools.newUser')} open={createOpen} footer={null} closable={!creating} maskClosable={!creating}
                onCancel={() => { if (!creating) { setCreateOpen(false); createForm.resetFields(); } }}>
                <Typography.Paragraph type="secondary">{t('adminTools.createHint')}</Typography.Paragraph>
                <Form form={createForm} layout="vertical" initialValues={{ role: 'USER' }} onFinish={createUser}>
                    <Form.Item name="username" label={t('username')} rules={[{ required: true, whitespace: true }, { min: 3, max: 50 }]}><Input autoComplete="off" /></Form.Item>
                    <Form.Item name="email" label={t('email')} rules={[{ required: true }, { type: 'email' }, { max: 200 }]}><Input autoComplete="off" /></Form.Item>
                    <Form.Item name="role" label={t('adminTools.role')}><Select options={[{ value: 'USER', label: t('adminTools.user') }, { value: 'PUBLISHER', label: t('adminTools.publisher') }]} /></Form.Item>
                    <Form.Item name="password" label={t('adminTools.initialPassword')} rules={[{ required: true }, { min: 12, max: 72, message: t('passwordLengthRule') }, { validator: (_, value) => !value || new TextEncoder().encode(value).length <= 72 ? Promise.resolve() : Promise.reject(new Error(t('passwordByteRule'))) }]}><Input.Password autoComplete="new-password" /></Form.Item>
                    <Form.Item name="confirm" label={t('confirmPassword')} dependencies={['password']} rules={[{ required: true }, ({ getFieldValue }) => ({ validator: (_, value) => !value || value === getFieldValue('password') ? Promise.resolve() : Promise.reject(new Error(t('passwordMismatch'))) })]}><Input.Password autoComplete="new-password" /></Form.Item>
                    <div className="flex justify-end gap-2"><Button disabled={creating} onClick={() => { setCreateOpen(false); createForm.resetFields(); }}>{t('cancel')}</Button><Button type="primary" htmlType="submit" loading={creating}>{t('adminTools.createUser')}</Button></div>
                </Form>
            </Modal>
            <Modal title={t('editUser')} open={!!editTarget} footer={null} closable={!savingEdit} maskClosable={!savingEdit}
                onCancel={() => { if (!savingEdit) { setEditTarget(null); editForm.resetFields(); } }}>
                <Typography.Paragraph type="secondary">{t('editUserHint')}</Typography.Paragraph>
                <Form form={editForm} layout="vertical" onFinish={submitEdit}>
                    <Form.Item name="username" label={t('username')} rules={[{ required: true, whitespace: true }, { min: 3, max: 50 }]}><Input autoComplete="off" /></Form.Item>
                    <Form.Item name="nickname" label={t('nickname')} rules={[{ required: true, whitespace: true }, { max: 20 }]}><Input autoComplete="off" /></Form.Item>
                    <Form.Item name="email" label={t('email')} rules={[{ required: true }, { type: 'email' }, { max: 200 }]}><Input autoComplete="off" /></Form.Item>
                    <Form.Item name="role" label={t('currentRole')} extra={editTarget?.id === user?.id ? t('cannotChangeOwnRole') : undefined}>
                        <Select
                            disabled={editTarget?.id === user?.id}
                            options={[
                                { value: 'USER', label: 'USER' },
                                { value: 'PUBLISHER', label: 'PUBLISHER' },
                                ...(editTarget?.role === 'ADMIN' ? [{ value: 'ADMIN', label: 'ADMIN' }] : []),
                            ]}
                        />
                    </Form.Item>
                    <div className="flex justify-end gap-2">
                        <Button disabled={savingEdit} onClick={() => { setEditTarget(null); editForm.resetFields(); }}>{t('cancel')}</Button>
                        <Button type="primary" htmlType="submit" loading={savingEdit}>{t('save')}</Button>
                    </div>
                </Form>
            </Modal>
            <Modal title={t('resetPassword')} open={!!resetTarget} footer={null} closable={!resettingPassword} maskClosable={!resettingPassword}
                onCancel={() => { if (!resettingPassword) { setResetTarget(null); resetForm.resetFields(); } }}>
                <Typography.Paragraph type="secondary">{t('resetPasswordHint', { username: resetTarget?.username })}</Typography.Paragraph>
                {resetTarget?.id === user?.id && (
                    <Typography.Paragraph type="warning">{t('resetOwnPasswordWarning')}</Typography.Paragraph>
                )}
                <Form form={resetForm} layout="vertical" onFinish={submitReset}>
                    <Form.Item name="password" label={t('newPassword')} rules={[{ required: true }, { min: 12, max: 72, message: t('passwordLengthRule') }, { validator: (_, value) => !value || new TextEncoder().encode(value).length <= 72 ? Promise.resolve() : Promise.reject(new Error(t('passwordByteRule'))) }]}><Input.Password autoComplete="new-password" /></Form.Item>
                    <Form.Item name="confirm" label={t('confirmPassword')} dependencies={['password']} rules={[{ required: true }, ({ getFieldValue }) => ({ validator: (_, value) => !value || value === getFieldValue('password') ? Promise.resolve() : Promise.reject(new Error(t('passwordMismatch'))) })]}><Input.Password autoComplete="new-password" /></Form.Item>
                    <div className="flex justify-end gap-2">
                        <Button disabled={resettingPassword} onClick={() => { setResetTarget(null); resetForm.resetFields(); }}>{t('cancel')}</Button>
                        <Button type="primary" danger htmlType="submit" loading={resettingPassword}>{t('resetPassword')}</Button>
                    </div>
                </Form>
            </Modal>
        </div>
    );
}
