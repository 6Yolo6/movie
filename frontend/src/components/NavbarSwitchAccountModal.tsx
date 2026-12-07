'use client';

import React, { useEffect, useState } from 'react';
import { App, Button, Form, Modal, Select, Tag } from 'antd';
import { useRouter } from 'next/navigation';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '../store/authStore';
import { api } from '../lib/api';

const ADMIN_BACKUP_KEY = 'admin-auth-backup';

interface SwitchableUser {
    id: number;
    username: string;
    role: string;
    enabled: boolean;
}

interface NavbarSwitchAccountModalProps {
    open: boolean;
    onClose: () => void;
    onSwitched: () => void;
}

export default function NavbarSwitchAccountModal({ open, onClose, onSwitched }: NavbarSwitchAccountModalProps) {
    const { user, token, login } = useAuthStore();
    const { t, i18n } = useTranslation();
    const { message } = App.useApp();
    const router = useRouter();
    const [form] = Form.useForm();
    const [users, setUsers] = useState<SwitchableUser[]>([]);
    const [loadingUsers, setLoadingUsers] = useState(false);
    const [switching, setSwitching] = useState(false);

    useEffect(() => {
        if (!open || !token || user?.role !== 'ADMIN') return;
        let active = true;
        setLoadingUsers(true);
        api('/api/admin/users?page=1&size=100', {
            headers: { Authorization: `Bearer ${token}` },
        })
            .then(async (res) => {
                if (!active) return;
                if (res.ok) {
                    const data = await res.json();
                    setUsers((data.records || []).filter((item: SwitchableUser) => item.enabled));
                } else {
                    message.error(i18n.t('usersLoadFailed'));
                }
            })
            .catch(() => {
                if (active) message.error(i18n.t('networkError'));
            })
            .finally(() => {
                if (active) setLoadingUsers(false);
            });
        return () => { active = false; };
    }, [i18n, message, open, token, user?.role]);

    const handleSwitchAccount = async (values: { userId: number }) => {
        if (!token || !user || user.role !== 'ADMIN') return;
        setSwitching(true);
        try {
            const res = await api(`/api/admin/users/${values.userId}/impersonate`, {
                method: 'POST',
                headers: { Authorization: `Bearer ${token}` },
            });
            const data = await res.json();
            if (!res.ok) {
                message.error(data.error || t('accountSwitchFailed'));
                return;
            }

            window.localStorage.setItem(ADMIN_BACKUP_KEY, JSON.stringify({ token, user }));
            login(data.token, data.user);
            form.resetFields();
            onSwitched();
            message.success(t('accountSwitched'));
            router.refresh();
        } catch {
            message.error(t('networkError'));
        } finally {
            setSwitching(false);
        }
    };

    return (
        <Modal
            title={t('switchAccount')}
            open={open}
            onCancel={onClose}
            footer={null}
            destroyOnHidden
        >
            <Form
                form={form}
                layout="vertical"
                onFinish={handleSwitchAccount}
            >
                <Form.Item name="userId" label={t('switchTargetUser')} rules={[{ required: true }]}>
                    <Select
                        showSearch
                        loading={loadingUsers}
                        placeholder={t('selectUser')}
                        optionFilterProp="label"
                    >
                        {users.map(item => (
                            <Select.Option
                                key={item.id}
                                value={item.id}
                                label={item.username}
                                disabled={item.id === user?.id}
                            >
                                <div className="flex items-center justify-between gap-3">
                                    <span>{item.username}</span>
                                    <Tag color={item.role === 'ADMIN' ? 'red' : item.role === 'PUBLISHER' ? 'blue' : 'default'}>
                                        {item.role}
                                    </Tag>
                                </div>
                            </Select.Option>
                        ))}
                    </Select>
                </Form.Item>
                <div className="flex justify-end gap-3">
                    <Button onClick={onClose}>{t('cancel')}</Button>
                    <Button type="primary" htmlType="submit" loading={switching}>
                        {t('switchAccount')}
                    </Button>
                </div>
            </Form>
        </Modal>
    );
}
