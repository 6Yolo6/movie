'use client';

import React, { useEffect, useEffectEvent, useState } from 'react';
import { Alert, App, Button, Form, Input } from 'antd';
import { LockOutlined, MailOutlined, SafetyCertificateOutlined, UserOutlined } from '@ant-design/icons';
import { AccountAccess } from '@/components/AccountPage';
import styles from '@/components/AccountPage.module.css';
import { useRouter, useSearchParams } from 'next/navigation';
import { authHref } from '../login/authRedirect';
import { api, readApiError } from '@/lib/api';
import { useTranslation } from 'react-i18next';

interface Values { username: string; email: string; password: string; confirm: string; emailCode?: string; inviteCode?: string }
interface Policy { publicRegistrationEnabled: boolean; invitationEnabled: boolean; inviteValid: boolean; registrationAllowed: boolean; registrationLimitReached: boolean; maxUsers: number; emailRequired: boolean; emailVerificationEnabled: boolean }

export default function RegisterPage() {
    return <React.Suspense fallback={<main className="min-h-[60svh]" aria-busy />}><RegisterForm /></React.Suspense>;
}

function RegisterForm() {
    const router = useRouter();
    const params = useSearchParams();
    const loginHref = authHref('/login', params.get('redirect'));
    const invite = params.get('invite') || '';
    const { message } = App.useApp();
    const { t, i18n } = useTranslation();
    const [form] = Form.useForm<Values>();
    const [policy, setPolicy] = useState<Policy | null>(null);
    const [checking, setChecking] = useState(false);
    const [sending, setSending] = useState(false);
    const [submitting, setSubmitting] = useState(false);

    const checkPolicy = async (invite?: string) => {
        setChecking(true);
        try {
            const q = invite?.trim() ? `?invite=${encodeURIComponent(invite.trim())}` : '';
            const r = await api(`/api/auth/registration-policy${q}`);
            if (r.ok) setPolicy(await r.json());
            else message.error(await readApiError(r, i18n.t('registerPolicyLoadFailed')));
        } catch {
            message.error(i18n.t('networkError'));
        } finally {
            setChecking(false);
        }
    };

    // Locale and theme changes must not restore the original invitation over an edit.
    const checkInitialPolicy = useEffectEvent(checkPolicy);

    useEffect(() => {
        form.setFieldValue('inviteCode', invite);
        void checkInitialPolicy(invite);
    }, [form, invite]);

    const sendCode = async () => {
        try {
            const email = await form.validateFields(['email']);
            setSending(true);
            const r = await api('/api/auth/email-code', {
                method: 'POST',
                body: JSON.stringify({ email: email.email, inviteCode: form.getFieldValue('inviteCode') }),
            });
            if (r.ok) message.success(t('registerCodeSent'));
            else message.error(await readApiError(r, t('registerSendCodeFailed')));
        } catch (error) {
            if (error && typeof error === 'object' && 'errorFields' in error) return;
            message.error(t('networkError'));
        } finally {
            setSending(false);
        }
    };

    const submit = async (v: Values) => {
        setSubmitting(true);
        try {
            const r = await api('/api/auth/register', {
                method: 'POST',
                body: JSON.stringify({ username: v.username, email: v.email, password: v.password, emailCode: v.emailCode, inviteCode: v.inviteCode }),
            });
            if (r.ok) {
                message.success(t('registerSuccess'));
                router.replace(loginHref);
            } else {
                message.error(await readApiError(r, t('registerFailed')));
            }
        } catch {
            message.error(t('networkError'));
        } finally {
            setSubmitting(false);
        }
    };

    const inviteOnly = policy && !policy.publicRegistrationEnabled;

    return (
        <AccountAccess register title={t('registerTitle')} prompt={t('registerHasAccount')} href={loginHref} action={t('loginSubmit')}>
            {policy?.registrationLimitReached && (
                <Alert type="error" showIcon title={t('registerLimitReachedTitle')} description={t('registerLimitReachedDesc')} />
            )}
            {inviteOnly && (
                <Alert type={policy.registrationAllowed ? 'success' : 'info'} showIcon
                    title={policy.registrationAllowed ? t('registerInviteValid') : t('registerInviteOnly')}
                    description={policy.registrationAllowed ? t('registerInviteValidDesc') : t('registerInviteOnlyDesc')} />
            )}
            {policy && !policy.emailVerificationEnabled && (
                <Alert type="warning" showIcon title={t('registerEmailOffTitle')} description={t('registerEmailOffDesc')} />
            )}
            <Form form={form} onFinish={submit} size="large" layout="vertical" requiredMark={false} scrollToFirstError={{ focus: true }}>
                {policy?.invitationEnabled && (
                    <Form.Item label={t('registerInviteCode')} htmlFor="inviteCode">
                        <div className={styles.code}>
                            <Form.Item name="inviteCode" noStyle rules={inviteOnly ? [{ required: true, message: t('registerInviteRequired') }] : []}>
                                <Input name="inviteCode" placeholder={t('registerInvitePlaceholder')} autoComplete="off"
                                    autoCapitalize="none" spellCheck={false} />
                            </Form.Item>
                            <Button loading={checking} onClick={() => checkPolicy(form.getFieldValue('inviteCode'))}>
                                {t('registerCheckInvite')}
                            </Button>
                        </div>
                    </Form.Item>
                )}
                <Form.Item name="username" label={t('username')} extra={t('registerUsernameHint')}
                    rules={[{ required: true, message: t('registerUsernameRequired') }, { min: 3, max: 50 }]}>
                    <Input name="username" prefix={<UserOutlined aria-hidden />} autoComplete="username" autoCapitalize="none" spellCheck={false} />
                </Form.Item>
                <Form.Item name="email" label={t('email')} extra={policy?.emailVerificationEnabled ? t('registerEmailHint') : undefined}
                    rules={[{ required: true, message: t('registerEmailRequired') }, { type: 'email', message: t('registerEmailInvalid') }]}>
                    <Input name="email" type="email" prefix={<MailOutlined aria-hidden />} placeholder={t('registerEmailPlaceholder')}
                        autoComplete="email" spellCheck={false} />
                </Form.Item>
                {policy?.emailVerificationEnabled && (
                    <Form.Item label={t('registerEmailCode')} htmlFor="emailCode">
                        <div className={styles.code}>
                            <Form.Item name="emailCode" noStyle rules={[{ required: true, message: t('registerEmailCodeRequired') }]}>
                                <Input name="emailCode" prefix={<SafetyCertificateOutlined aria-hidden />} autoComplete="one-time-code" spellCheck={false} />
                            </Form.Item>
                            <Button loading={sending} disabled={!policy.registrationAllowed} onClick={sendCode}>{t('registerSendCode')}</Button>
                        </div>
                    </Form.Item>
                )}
                <div className={styles.passwordPair}>
                    <Form.Item name="password" label={t('password')} extra={t('registerPasswordRule')}
                        rules={[{ required: true }, { min: 12, max: 72, message: t('registerPasswordRule') }, { validator: (_, v) => !v || new TextEncoder().encode(v).length <= 72 ? Promise.resolve() : Promise.reject(new Error(t('registerPasswordByteRule'))) }]}>
                        <Input.Password name="password" prefix={<LockOutlined aria-hidden />} autoComplete="new-password" />
                    </Form.Item>
                    <Form.Item name="confirm" label={t('registerConfirmPassword')} dependencies={['password']}
                        rules={[{ required: true }, ({ getFieldValue }) => ({ validator(_, v) { return !v || v === getFieldValue('password') ? Promise.resolve() : Promise.reject(new Error(t('registerPasswordMismatch'))); } })]}>
                        <Input.Password name="confirm" prefix={<LockOutlined aria-hidden />} autoComplete="new-password" />
                    </Form.Item>
                </div>
                <Button block type="primary" htmlType="submit" loading={submitting} disabled={!policy?.registrationAllowed}>
                    {t('registerSubmit')}
                </Button>
            </Form>
        </AccountAccess>
    );
}
