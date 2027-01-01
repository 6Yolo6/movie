'use client';

import React, { useEffect, useRef, useState } from 'react';
import { Alert, App, Button, Form, Input, Tag } from 'antd';
import { MailOutlined, SafetyCertificateOutlined, SmileOutlined } from '@ant-design/icons';
import { useAuthStore } from '@/store/authStore';
import { useRouter } from 'next/navigation';
import { AccountPage, useAccountHydrated } from '@/components/AccountPage';
import useCodeCooldown from '@/hooks/useCodeCooldown';
import styles from '@/components/AccountPage.module.css';
import { api, isCurrentAuthToken, readApiError } from '@/lib/api';
import { formatDateTime } from '@/lib/formatters';
import { useTranslation } from 'react-i18next';

interface NicknameValues { nickname: string }
interface ChangeEmailValues { email: string; emailCode?: string }
interface ResetPasswordValues { password: string; confirm: string; emailCode?: string }

function isFormValidationError(error: unknown): boolean {
    return !!error && typeof error === 'object' && 'errorFields' in error;
}

export default function ProfilePage() {
    const userId = useAuthStore(state => state.user?.id);
    return <ProfileSettings key={userId} />;
}

function ProfileSettings() {
    const { user, token, login, logout } = useAuthStore();
    const router = useRouter();
    const hydrated = useAccountHydrated();
    const { message } = App.useApp();
    const { t } = useTranslation();
    const [emailForm] = Form.useForm<ChangeEmailValues>();
    const [passwordForm] = Form.useForm<ResetPasswordValues>();
    const [nicknameForm] = Form.useForm<NicknameValues>();
    const nicknameEdited = useRef(false);
    const emailCooldown = useCodeCooldown(Form.useWatch('email', emailForm));
    const passwordCooldown = useCodeCooldown(user?.email);
    const [refresh, setRefresh] = useState(0);
    const [loadFailed, setLoadFailed] = useState(false);
    const profileRead = useRef<AbortController | null>(null);
    const [sendingEmailCode, setSendingEmailCode] = useState(false);
    const [sendingPasswordCode, setSendingPasswordCode] = useState(false);
    const [savingEmail, setSavingEmail] = useState(false);
    const [savingPassword, setSavingPassword] = useState(false);
    const [savingNickname, setSavingNickname] = useState(false);

    const emailVerificationEnabled = user?.emailVerificationEnabled ?? true;
    const emailChangeLockedUntil = user?.emailChangeAvailableAt || null;

    useEffect(() => {
        if (hydrated && !token) router.replace('/login?redirect=/profile');
    }, [hydrated, token, router]);

    useEffect(() => {
        if (!hydrated || !token) return;
        const controller = new AbortController();
        profileRead.current = controller;
        api('/api/auth/me', { signal: controller.signal })
            .then(response => {
                if (!response.ok) throw new Error('Profile unavailable');
                return response.json();
            })
            .then(profile => {
                if (controller.signal.aborted || !isCurrentAuthToken(token)) return;
                login(token, profile);
                setLoadFailed(false);
            })
            .catch(() => { if (!controller.signal.aborted && isCurrentAuthToken(token)) setLoadFailed(true); });
        return () => controller.abort();
    }, [hydrated, token, login, refresh]);

    useEffect(() => {
        if (hydrated && user && !nicknameEdited.current) {
            nicknameForm.setFieldValue('nickname', user.nickname || user.username || '');
        }
    }, [hydrated, nicknameForm, user]);

    const reportFailure = async (response: Response, fallback: string) => {
        const reason = await readApiError(response, fallback);
        if (isCurrentAuthToken(token)) message.error(reason);
    };

    const submitNickname = async (values: NicknameValues) => {
        if (!token || !user) return;
        setSavingNickname(true);
        try {
            const res = await api('/api/auth/profile', {
                method: 'PUT',
                headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
                body: JSON.stringify({ nickname: values.nickname.trim() }),
            });
            if (!res.ok) {
                await reportFailure(res, t('profileNicknameFailed'));
                return;
            }
            const data = await res.json();
            const current = useAuthStore.getState();
            if (!current.user || !isCurrentAuthToken(token)) return;
            profileRead.current?.abort();
            message.success(t('profileNicknameUpdated'));
            if (nicknameForm.getFieldValue('nickname') === values.nickname) nicknameEdited.current = false;
            login(token, { ...current.user, nickname: data.nickname });
        } catch {
            if (isCurrentAuthToken(token)) message.error(t('networkError'));
        } finally {
            setSavingNickname(false);
        }
    };

    const sendPasswordCode = async () => {
        if (!token) return;
        if (sendingPasswordCode || passwordCooldown.remaining) return;
        setSendingPasswordCode(true);
        try {
            const res = await api('/api/auth/reset-password/code', {
                method: 'POST',
                headers: { Authorization: `Bearer ${token}` },
            });
            if (!res.ok) {
                await reportFailure(res, t('profileSendCodeFailed'));
                return;
            }
            if (!isCurrentAuthToken(token)) return;
            passwordCooldown.sent();
            passwordForm.scrollToField('emailCode', { focus: true, block: 'nearest' });
            message.success(t('profileCodeSent'));
        } catch {
            if (isCurrentAuthToken(token)) message.error(t('networkError'));
        } finally {
            setSendingPasswordCode(false);
        }
    };

    const sendEmailCode = async () => {
        if (!token) return;
        if (sendingEmailCode || emailCooldown.remaining) return;
        let values: ChangeEmailValues;
        try {
            values = await emailForm.validateFields(['email']);
        } catch (error) {
            if (isFormValidationError(error)) return;
            throw error;
        }
        if (!isCurrentAuthToken(token)) return;
        setSendingEmailCode(true);
        try {
            const res = await api('/api/auth/email/code', {
                method: 'POST',
                headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
                body: JSON.stringify({ email: values.email.trim() }),
            });
            if (!res.ok) {
                await reportFailure(res, t('profileSendCodeFailed'));
                return;
            }
            if (!isCurrentAuthToken(token)) return;
            emailCooldown.sent();
            emailForm.scrollToField('emailCode', { focus: true, block: 'nearest' });
            message.success(t('profileCodeSent'));
        } catch {
            if (isCurrentAuthToken(token)) message.error(t('networkError'));
        } finally {
            setSendingEmailCode(false);
        }
    };

    const submitEmail = async (values: ChangeEmailValues) => {
        if (!token || !user) return;
        setSavingEmail(true);
        try {
            const res = await api('/api/auth/email', {
                method: 'PUT',
                headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
                body: JSON.stringify({ email: values.email.trim(), emailCode: values.emailCode }),
            });
            if (!res.ok) {
                await reportFailure(res, t('profileEmailChangeFailed'));
                return;
            }
            const data = await res.json();
            const current = useAuthStore.getState();
            if (!current.user || !isCurrentAuthToken(token)) return;
            profileRead.current?.abort();
            message.success(t('profileEmailChanged'));
            emailForm.resetFields();
            login(token, { ...current.user, email: data.email, emailUpdatedAt: data.emailUpdatedAt, emailChangeAvailableAt: data.emailChangeAvailableAt });
        } catch {
            if (isCurrentAuthToken(token)) message.error(t('networkError'));
        } finally {
            setSavingEmail(false);
        }
    };

    const submitPassword = async (values: ResetPasswordValues) => {
        if (!token) return;
        setSavingPassword(true);
        try {
            const res = await api('/api/auth/reset-password', {
                method: 'POST',
                headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
                body: JSON.stringify({ password: values.password, emailCode: values.emailCode }),
            });
            if (!res.ok) {
                await reportFailure(res, t('profilePasswordFailed'));
                return;
            }
            if (!isCurrentAuthToken(token)) return;
            message.success(t('profilePasswordUpdatedAllDevices'));
            profileRead.current?.abort();
            logout();
            router.replace('/login?redirect=/profile');
        } catch {
            if (isCurrentAuthToken(token)) message.error(t('networkError'));
        } finally {
            setSavingPassword(false);
        }
    };

    if (!hydrated || !user || !token) return <main className="min-h-[60svh]" aria-busy />;

    const codeRule = emailVerificationEnabled
        ? [{ required: true, message: t('profileEmailCodeRequired') }]
        : [];

    const displayName = user.nickname || user.username;

    return (
        <AccountPage
            title={displayName}
            leading={<span aria-hidden className={styles.avatar}>{Array.from(displayName)[0]?.toUpperCase()}</span>}
            description={
                <div className="flex flex-wrap items-center gap-2">
                    <Tag className="!m-0">{user.role}</Tag>
                    <span>{user.email || t('profileNoEmail')}</span>
                </div>
            }
        >
            {loadFailed && <Alert type="warning" title={t('library.profileRetry')} showIcon className="!mb-4"
                action={<Button onClick={() => { setLoadFailed(false); setRefresh(n => n + 1); }}>{t('retry')}</Button>} />}
            <div className={`${styles.panel} ${styles.settings}`}>
                <section className={styles.setting}>
                    <div>
                        <h2>{t('profileBasicInfo')}</h2>
                        <p>{t('profileUsernameImmutable', { username: user.username })}</p>
                        <p>{t('profileLoginHint')}</p>
                    </div>
                    <Form form={nicknameForm} onFinish={submitNickname} onValuesChange={() => { nicknameEdited.current = true; }}
                        layout="vertical" scrollToFirstError={{ focus: true }}>
                        <Form.Item
                            name="nickname"
                            label={t('nickname')}
                            rules={[{ required: true, whitespace: true, message: t('profileNicknameRequired') }, { max: 20, message: t('profileNicknameRule') }]}
                        >
                            <Input name="nickname" prefix={<SmileOutlined aria-hidden />} maxLength={20} showCount autoComplete="nickname" />
                        </Form.Item>
                        <Button type="primary" htmlType="submit" loading={savingNickname}>{t('profileNicknameSave')}</Button>
                    </Form>
                </section>
                <section className={styles.setting}>
                    <div>
                        <h2>{t('profileEmailSettings')}</h2>
                        {emailChangeLockedUntil && (
                            <Alert className="!mt-4" type="info" showIcon title={t('profileEmailChangeLocked', { time: formatDateTime(emailChangeLockedUntil) })} />
                        )}
                        {!emailVerificationEnabled && (
                            <Alert className="!mt-4" type="warning" showIcon title={t('profileEmailVerificationOff')} />
                        )}
                    </div>
                    <Form form={emailForm} name="profile-email" onFinish={submitEmail} layout="vertical"
                        disabled={!!emailChangeLockedUntil} scrollToFirstError={{ focus: true }}>
                        <Form.Item
                            name="email"
                            label={t('profileNewEmail')}
                            rules={[{ required: true, message: t('registerEmailRequired') }, { type: 'email', message: t('registerEmailInvalid') }]}
                        >
                            <Input name="email" type="email" prefix={<MailOutlined aria-hidden />} placeholder={t('registerEmailPlaceholder')}
                                autoComplete="email" spellCheck={false} />
                        </Form.Item>
                        {emailVerificationEnabled && (
                            <Form.Item label={t('profileEmailCode')} htmlFor="profile-email_emailCode">
                                <div className={styles.code}>
                                    <Form.Item name="emailCode" noStyle rules={codeRule}>
                                        <Input name="emailCode" inputMode="numeric" maxLength={6} prefix={<SafetyCertificateOutlined aria-hidden />} autoComplete="one-time-code" spellCheck={false} />
                                    </Form.Item>
                                    <Button loading={sendingEmailCode} disabled={!!emailChangeLockedUntil || !!emailCooldown.remaining} onClick={sendEmailCode}>
                                        {emailCooldown.remaining ? t('library.resend', { seconds: emailCooldown.remaining }) : t('profileSendCode')}
                                    </Button>
                                </div>
                            </Form.Item>
                        )}
                        <Button type="primary" htmlType="submit" loading={savingEmail} disabled={!!emailChangeLockedUntil}>
                            {t('profileEmailChange')}
                        </Button>
                    </Form>
                </section>
                <section className={styles.setting}>
                    <div>
                        <h2>{t('profileSecuritySettings')}</h2>
                        {emailVerificationEnabled && user.email && (
                            <p>{t('profilePasswordCodeHint', { email: user.email })}</p>
                        )}
                        {!user.email && <p>{t('library.bindEmail')}</p>}
                        <p>{t('resetOwnPasswordWarning')}</p>
                    </div>
                    <Form form={passwordForm} disabled={!user.email} name="profile-password" onFinish={submitPassword} layout="vertical" scrollToFirstError={{ focus: true }}>
                        <Form.Item
                            name="password"
                            label={t('profileNewPassword')}
                            extra={t('registerPasswordRule')}
                            rules={[{ required: true }, { min: 12, message: t('registerPasswordRule') }, { validator: (_, v) => !v || new TextEncoder().encode(v).length <= 72 ? Promise.resolve() : Promise.reject(new Error(t('registerPasswordByteRule'))) }]}
                        >
                            <Input.Password name="password" autoComplete="new-password" />
                        </Form.Item>
                        <Form.Item
                            name="confirm"
                            label={t('registerConfirmPassword')}
                            dependencies={['password']}
                            rules={[{ required: true }, ({ getFieldValue }) => ({ validator(_, v) { return !v || v === getFieldValue('password') ? Promise.resolve() : Promise.reject(new Error(t('registerPasswordMismatch'))); } })]}
                        >
                            <Input.Password name="confirm" autoComplete="new-password" />
                        </Form.Item>
                        {emailVerificationEnabled && (
                            <Form.Item label={t('profileEmailCode')} htmlFor="profile-password_emailCode">
                                <div className={styles.code}>
                                    <Form.Item name="emailCode" noStyle rules={codeRule}>
                                        <Input name="emailCode" inputMode="numeric" maxLength={6} prefix={<SafetyCertificateOutlined aria-hidden />} autoComplete="one-time-code" spellCheck={false} />
                                    </Form.Item>
                                    <Button loading={sendingPasswordCode} disabled={!user.email || !!passwordCooldown.remaining} onClick={sendPasswordCode}>
                                        {passwordCooldown.remaining ? t('library.resend', { seconds: passwordCooldown.remaining }) : t('profileSendCode')}
                                    </Button>
                                </div>
                            </Form.Item>
                        )}
                        <Button type="primary" htmlType="submit" loading={savingPassword}>{t('profileUpdatePassword')}</Button>
                    </Form>
                </section>
            </div>
        </AccountPage>
    );
}
