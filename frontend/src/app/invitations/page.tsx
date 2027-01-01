'use client';

import { Alert, App, Button, Empty, Spin, Tag } from 'antd';
import { CopyOutlined, MailOutlined } from '@ant-design/icons';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { AccountGate, AccountPage, useAccountHydrated } from '@/components/AccountPage';
import styles from '@/components/AccountPage.module.css';
import { useAccountAction, useAccountQuery } from '@/hooks/useAccountQuery';
import { useAuthStore } from '@/store/authStore';
import { api, readApiError } from '@/lib/api';

interface Invitation {
    id: number;
    code_hint: string;
    max_uses: number;
    used_count: number;
    expires_at: string;
    status: string;
}

interface Invitations {
    eligible: boolean;
    remaining: number;
    items: Invitation[];
}

function InvitationStatus({ item }: { item: Invitation }) {
    const { t } = useTranslation();
    const [loadedAt] = useState(Date.now);
    if (item.status === 'REVOKED') return <Tag>{t('member.inviteRevoked')}</Tag>;
    if (item.status === 'EXHAUSTED' || item.used_count >= item.max_uses) return <Tag>{t('member.inviteUsed')}</Tag>;
    if (item.status === 'EXPIRED' || Date.parse(item.expires_at) <= loadedAt) return <Tag>{t('member.inviteExpired')}</Tag>;
    if (item.status === 'ACTIVE') return <Tag color="green">{t('member.inviteActive')}</Tag>;
    return <Tag>{t('unknown')}</Tag>;
}

function InvitationList() {
    const { message } = App.useApp();
    const { t, i18n } = useTranslation();
    const [newLink, setNewLink] = useState('');
    const { data, failed, refresh } = useAccountQuery<Invitations>('/api/invitations', result => {
        if (!Array.isArray(result.items) || !Number.isSafeInteger(result.remaining)) throw new Error('Invalid invitation list');
    });
    const { pending, run } = useAccountAction<'create' | 'copy'>();

    const copy = async (link: string, signal: AbortSignal, created = false) => {
        try {
            await navigator.clipboard.writeText(link);
            if (!signal.aborted) message.success(t(created ? 'invitationCopied' : 'copySuccess'));
        } catch {
            if (!signal.aborted) message.warning(t(created ? 'invitationCopyManually' : 'copyFailed'));
        }
    };
    const create = () => run('create', async signal => {
        const response = await api('/api/invitations', { method: 'POST', signal });
        if (!response.ok) {
            const error = await readApiError(response, t('operationFailed'));
            if (!signal.aborted) message.error(error);
            return;
        }
        const { invitePath } = await response.json();
        if (signal.aborted) return;
        if (!invitePath?.startsWith('/register?invite=')) {
            message.error(t('operationFailed'));
            refresh();
            return;
        }
        const link = window.location.origin + invitePath;
        setNewLink(link);
        refresh();
        await copy(link, signal, true);
    });

    return (
        <AccountPage title={t('invitationTitle')} description={t('invitationHint')}>
            <div className={styles.panel}>
                {newLink && (
                    <section className="mb-5 rounded-xl bg-[var(--accent-soft)] p-4">
                        <h2 className="font-semibold">{t('member.inviteLink')}</h2>
                        <p role="status" className="my-3 select-all text-sm leading-relaxed">{newLink}</p>
                        <div className="flex flex-wrap items-center gap-2">
                            <Button icon={<CopyOutlined aria-hidden />} loading={pending === 'copy'} disabled={!!pending}
                                onClick={() => run('copy', signal => copy(newLink, signal))}>{t('copy')}</Button>
                            <Button type="text" onClick={() => setNewLink('')}>{t('member.inviteHide')}</Button>
                        </div>
                    </section>
                )}
                {failed && <Alert type="error" title={t('member.inviteError')} showIcon
                    action={<Button onClick={refresh}>{t('retry')}</Button>} />}
                {!data && !failed && <div className="grid min-h-44 place-content-center" role="status" aria-label={t('loading')}><Spin /></div>}
                {data && <>
                    <div className="mb-5 flex flex-wrap items-center justify-between gap-3">
                        <div className="flex flex-wrap items-center gap-2">
                            <Tag color={data.eligible ? 'green' : 'default'}>
                                {data.eligible ? t('invitationEligible') : t('invitationIneligible')}
                            </Tag>
                            {data.eligible && <span className="tabular-nums">{t('invitationRemaining', { count: data.remaining })}</span>}
                        </div>
                        {!newLink && <Button type="primary" className="max-sm:w-full" disabled={!data.eligible || data.remaining <= 0}
                            loading={pending === 'create'} onClick={create}>{t('invitationCreate')}</Button>}
                    </div>
                    {data.items.length === 0 && <Empty description={t('invitationEmpty')} image={Empty.PRESENTED_IMAGE_SIMPLE} />}
                    <ul>
                        {data.items.map(item => (
                            <li key={item.id} className="flex flex-wrap items-center justify-between gap-2 border-t border-[var(--line)] py-4 last:pb-0">
                                <span className="inline-flex items-center gap-3 font-semibold">
                                    {item.code_hint}<InvitationStatus item={item} />
                                </span>
                                <span className="text-sm text-[var(--muted)] tabular-nums">
                                    {t('invitationUsage', { used: item.used_count, limit: item.max_uses,
                                        date: new Date(item.expires_at).toLocaleString(i18n.language) })}
                                </span>
                            </li>
                        ))}
                    </ul>
                </>}
            </div>
        </AccountPage>
    );
}

export default function InvitationsPage() {
    const { token, user } = useAuthStore();
    const { t } = useTranslation();
    const hydrated = useAccountHydrated();
    if (!hydrated) return <main className="min-h-[60svh]" aria-busy />;
    if (!token || !user) return (
        <AccountGate title={t('invitationTitle')} description={t('loginRequired')} leading={<MailOutlined aria-hidden />}
            href="/login?redirect=/invitations" action={t('signIn')} />
    );
    return <InvitationList key={user.id} />;
}
