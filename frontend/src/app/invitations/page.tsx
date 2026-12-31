'use client';

import { Alert, App, Button, List, Space, Tag, Typography } from 'antd';
import { useCallback, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { AccountPage } from '@/components/AccountPage';
import styles from '@/components/AccountPage.module.css';
import { api, readApiError } from '@/lib/api';

interface Item {
    id: number;
    code_hint: string;
    max_uses: number;
    used_count: number;
    expires_at: string;
    status: string;
}

interface Data {
    eligible: boolean;
    remaining: number;
    items: Item[];
}

export default function InvitationsPage() {
    const { message } = App.useApp();
    const { t, i18n } = useTranslation();
    const [data, setData] = useState<Data | null>(null);
    const [error, setError] = useState('');
    const [creating, setCreating] = useState(false);
    const [newLink, setNewLink] = useState('');

    const load = useCallback(async () => {
        setError('');
        try {
            const response = await api('/api/invitations');
            if (response.ok) setData(await response.json());
            else setError(await readApiError(response, i18n.t('operationFailed')));
        } catch {
            setError(i18n.t('networkError'));
        }
    }, [i18n]);

    useEffect(() => { void load(); }, [load]);

    const create = async () => {
        setCreating(true);
        try {
            const response = await api('/api/invitations', { method: 'POST' });
            if (!response.ok) {
                message.error(await readApiError(response, t('operationFailed')));
                return;
            }
            const { invitePath } = await response.json();
            const link = `${window.location.origin}${invitePath}`;
            setNewLink(link);
            try {
                await navigator.clipboard.writeText(link);
                message.success(t('invitationCopied'));
            } catch {
                message.warning(t('invitationCopyManually'));
            }
            await load();
        } catch {
            message.error(t('networkError'));
        } finally {
            setCreating(false);
        }
    };

    return (
        <AccountPage title={t('invitationTitle')} description={t('invitationHint')}>
            <div className={styles.panel}>
                {error && <Alert type="error" title={error} showIcon
                    action={<Button onClick={load}>{t('retry')}</Button>} />}
                {data && (
                    <div className="mb-4 flex flex-wrap justify-between items-center gap-4">
                        <Space wrap>
                            <Tag color={data.eligible ? 'green' : 'default'}>
                                {data.eligible ? t('invitationEligible') : t('invitationIneligible')}
                            </Tag>
                            <span className="tabular-nums">{t('invitationRemaining', { count: data.remaining })}</span>
                        </Space>
                        <Button type="primary" disabled={!data.eligible || !data.remaining || !!error} loading={creating} onClick={create}>
                            {t('invitationCreate')}
                        </Button>
                    </div>
                )}
                {newLink && <Typography.Paragraph role="status" copyable={{ text: newLink }} code>{newLink}</Typography.Paragraph>}
                {(!error || data) && (
                    <List loading={!data} dataSource={data?.items || []} rowKey="id" locale={{ emptyText: t('invitationEmpty') }}
                        renderItem={item => (
                            <List.Item>
                                <List.Item.Meta
                                    title={<Space wrap><span>{item.code_hint}</span><Tag>{item.status}</Tag></Space>}
                                    description={t('invitationUsage', {
                                        used: item.used_count,
                                        limit: item.max_uses,
                                        date: new Date(item.expires_at).toLocaleString(i18n.language),
                                    })}
                                />
                            </List.Item>
                        )} />
                )}
            </div>
        </AccountPage>
    );
}
