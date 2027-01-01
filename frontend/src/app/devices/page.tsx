'use client';

import { Alert, App, Button, Empty, Popconfirm, Spin, Tag } from 'antd';
import { DesktopOutlined, MobileOutlined } from '@ant-design/icons';
import { useEffect } from 'react';
import { useRouter } from 'next/navigation';
import { useTranslation } from 'react-i18next';
import { apiJson, isCurrentAuthToken } from '@/lib/api';
import { AccountPage, useAccountHydrated } from '@/components/AccountPage';
import { useAccountAction, useAccountQuery } from '@/hooks/useAccountQuery';
import { useAuthStore } from '@/store/authStore';
import styles from '@/components/AccountPage.module.css';

interface LoginDevice {
    id: number;
    deviceName: string;
    ipAddress?: string;
    loginAt: string;
    lastSeenAt: string;
    current?: boolean;
}

function DeviceList() {
    const { message } = App.useApp();
    const { t, i18n } = useTranslation();
    const token = useAuthStore(state => state.token);
    const { data, failed, refresh } = useAccountQuery<{ devices: LoginDevice[] }>('/api/auth/devices', result => {
        if (!Array.isArray(result.devices)) throw new Error('Invalid device list');
    });
    const { pending, run } = useAccountAction<number>();
    const devices = data?.devices.slice().sort((a, b) => Number(!!b.current) - Number(!!a.current));
    const revoke = (device: LoginDevice) => run(device.id, async signal => {
        try {
            const response = await apiJson<{ revoked: boolean }>('/api/auth/devices/' + device.id, { method: 'DELETE', signal });
            if (signal.aborted || !isCurrentAuthToken(token)) return;
            if (!response.revoked) {
                message.error(t('deviceRevokeFailed'));
                refresh();
                return;
            }
            message.success(t('deviceRevoked'));
            if (device.current) {
                useAuthStore.getState().logout();
            } else {
                refresh();
            }
        } catch {
            if (!signal.aborted && isCurrentAuthToken(token)) message.error(t('deviceRevokeFailed'));
        }
    });
    return (
        <AccountPage title={t('loginDevices')} description={t('loginDevicesHint')}>
            <div className={styles.panel}>
                {failed && <Alert type="error" showIcon title={t('devicesLoadFailed')}
                    action={<Button onClick={refresh}>{t('retry')}</Button>} />}
                {!data && !failed && <div className="grid min-h-44 place-content-center" role="status" aria-label={t('loading')}><Spin /></div>}
                {devices?.length === 0 && <Empty description={t('noLoginDevices')} image={Empty.PRESENTED_IMAGE_SIMPLE} />}
                <ul className="divide-y divide-[var(--line)]">
                    {devices?.map(device => {
                        const Icon = /Android|iOS|iPhone|iPad/i.test(device.deviceName) ? MobileOutlined : DesktopOutlined;
                        const name = device.deviceName || t('unknownDevice');
                        return (
                            <li key={device.id} className="grid items-center gap-3 py-5 first:pt-0 last:pb-0 sm:grid-cols-[1fr_auto]">
                                <div className="min-w-0">
                                    <div className="flex flex-wrap items-center gap-2">
                                        <Icon aria-hidden className="text-xl text-[var(--accent)]" />
                                        <h2 className="text-lg font-semibold">{name}</h2>
                                        {device.current && <Tag color="green">{t('currentDevice')}</Tag>}
                                    </div>
                                    <dl className="mt-3 grid grid-cols-[auto_1fr] gap-x-4 gap-y-1 text-sm tabular-nums sm:ml-7">
                                        <dt className="text-[var(--muted)]">{t('lastSeenAt')}</dt>
                                        <dd><time dateTime={device.lastSeenAt}>{new Date(device.lastSeenAt).toLocaleString(i18n.language)}</time></dd>
                                        <dt className="text-[var(--muted)]">{t('loginIp')}</dt>
                                        <dd>{device.ipAddress || '—'}</dd>
                                        <dt className="text-[var(--muted)]">{t('loginAt')}</dt>
                                        <dd><time dateTime={device.loginAt}>{new Date(device.loginAt).toLocaleString(i18n.language)}</time></dd>
                                    </dl>
                                </div>
                                <Popconfirm title={t('revokeDeviceConfirm')} okType="danger" okText={t('revokeDevice')}
                                    cancelText={t('cancel')} onConfirm={() => revoke(device)}
                                    description={device.current ? t('member.signOutCurrent') : name}
                                    styles={{ root: { maxWidth: 'min(340px, 92vw)', overflowWrap: 'anywhere' } }}>
                                    <Button className="justify-self-end" danger loading={pending === device.id}
                                        disabled={pending !== undefined}>{t('revokeDevice')}</Button>
                                </Popconfirm>
                            </li>
                        );
                    })}
                </ul>
            </div>
        </AccountPage>
    );
}

export default function LoginDevicesPage() {
    const { token, user } = useAuthStore();
    const hydrated = useAccountHydrated();
    const router = useRouter();
    useEffect(() => {
        if (hydrated && (!token || !user)) router.replace('/login?redirect=/devices');
    }, [hydrated, token, user, router]);
    if (!hydrated || !user || !token) return <main className="min-h-[60svh]" aria-busy />;
    return <DeviceList key={user.id} />;
}
