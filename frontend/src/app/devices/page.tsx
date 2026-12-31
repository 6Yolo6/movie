"use client";

import { App, Button, List, Popconfirm, Space, Tag } from "antd";
import { DesktopOutlined, MobileOutlined } from "@ant-design/icons";
import { useCallback, useEffect, useState } from "react";
import { useRouter } from "next/navigation";
import { useTranslation } from "react-i18next";
import { api, readApiError } from "@/lib/api";
import { AccountPage, useAccountHydrated } from "@/components/AccountPage";
import styles from "@/components/AccountPage.module.css";
import { useAuthStore } from "@/store/authStore";

interface LoginDevice {
    id: number;
    deviceName: string;
    ipAddress?: string;
    userAgent?: string;
    loginAt: string;
    lastSeenAt: string;
    expiresAt: string;
    current?: boolean;
}

export default function LoginDevicesPage() {
    const { user, token, logout } = useAuthStore();
    const { message } = App.useApp();
    const { t, i18n } = useTranslation();
    const router = useRouter();
    const hydrated = useAccountHydrated();
    const [devices, setDevices] = useState<LoginDevice[]>([]);
    const [loading, setLoading] = useState(true);
    const [revoking, setRevoking] = useState<number | null>(null);

    const load = useCallback(async () => {
        if (!token) { setLoading(false); return; }
        setLoading(true);
        try {
            const response = await api('/api/auth/devices', { headers: { Authorization: `Bearer ${token}` } });
            if (!response.ok) {
                message.error(await readApiError(response, i18n.t('devicesLoadFailed')));
                return;
            }
            const data = await response.json();
            setDevices(data.devices || []);
        } catch {
            message.error(i18n.t('devicesLoadFailed'));
        } finally {
            setLoading(false);
        }
    }, [i18n, message, token]);

    useEffect(() => {
        if (!hydrated) return;
        if (!user) { router.replace('/login?redirect=/devices'); return; }
        void load();
    }, [hydrated, load, router, user]);

    const revoke = async (device: LoginDevice) => {
        setRevoking(device.id);
        try {
            const response = await api(`/api/auth/devices/${device.id}`, {
                method: 'DELETE',
                headers: { Authorization: `Bearer ${token}` },
            });
            if (!response.ok) {
                message.error(await readApiError(response, t('deviceRevokeFailed')));
                return;
            }
            if (device.current) {
                logout();
                message.success(t('deviceRevoked'));
                router.push('/login');
            } else {
                message.success(t('deviceRevoked'));
                void load();
            }
        } catch {
            message.error(t('deviceRevokeFailed'));
        } finally {
            setRevoking(null);
        }
    };

    return (
        <AccountPage title={t('loginDevices')} description={t('loginDevicesHint')}>
            <div className={`${styles.panel} ${styles.list}`}>
                <List
                    loading={loading}
                    locale={{ emptyText: t('noLoginDevices') }}
                    dataSource={devices}
                    renderItem={(device) => (
                        <List.Item actions={[
                            <Popconfirm key="revoke" title={t('revokeDeviceConfirm')} onConfirm={() => revoke(device)} okType="danger"
                                okText={t('revokeDevice')} cancelText={t('cancel')}>
                                <Button danger loading={revoking === device.id}>{t('revokeDevice')}</Button>
                            </Popconfirm>,
                        ]}>
                            <List.Item.Meta
                                avatar={device.deviceName?.includes('Android') || device.deviceName?.includes('iOS')
                                    ? <MobileOutlined aria-hidden className="text-2xl" />
                                    : <DesktopOutlined aria-hidden className="text-2xl" />}
                                title={
                                    <Space wrap>
                                        {device.deviceName || t('unknownDevice')}
                                        {device.current && <Tag color="green">{t('currentDevice')}</Tag>}
                                    </Space>
                                }
                                description={
                                    <div className="space-y-1 text-sm tabular-nums">
                                        <div>{t('loginIp')}: {device.ipAddress || '-'}</div>
                                        <div>{t('loginAt')}: {new Date(device.loginAt).toLocaleString(i18n.language)}</div>
                                        <div>{t('lastSeenAt')}: {new Date(device.lastSeenAt).toLocaleString(i18n.language)}</div>
                                    </div>
                                }
                            />
                        </List.Item>
                    )}
                />
            </div>
        </AccountPage>
    );
}
