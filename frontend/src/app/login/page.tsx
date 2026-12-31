'use client';

import { Suspense, useState } from 'react';
import { Form, Input, Button, App } from 'antd';
import { UserOutlined, LockOutlined } from '@ant-design/icons';
import { AccountAccess } from '@/components/AccountPage';
import { useRouter, useSearchParams } from 'next/navigation';
import { authHref, safeRedirectPath } from './authRedirect';
import { useAuthStore } from '@/store/authStore';
import { api } from '@/lib/api';
import { useTranslation } from 'react-i18next';

interface LoginFormValues {
    username: string;
    password: string;
}

export default function LoginPage() {
    return <Suspense fallback={<main className="min-h-[60svh]" aria-busy />}><LoginForm /></Suspense>;
}

function LoginForm() {
    const router = useRouter();
    const redirect = useSearchParams().get('redirect');
    const login = useAuthStore((state) => state.login);
    const { message } = App.useApp();
    const { t } = useTranslation();
    const [submitting, setSubmitting] = useState(false);

    const onFinish = async (values: LoginFormValues) => {
        if (submitting) return;
        setSubmitting(true);
        try {
            const res = await api('/api/auth/login', {
                method: 'POST',
                body: JSON.stringify(values),
            });
            const data = await res.json();

            if (res.ok) {
                // Fetch real user info first, then navigate
                const meRes = await api('/api/auth/me', {
                    headers: { 'Authorization': `Bearer ${data.token}` }
                });
                if (meRes.ok) {
                    const me = await meRes.json();
                    login(data.token, me);
                    message.success(t('loginSuccess'));
                    router.replace(safeRedirectPath(redirect));
                } else {
                    message.error(t('loginUserInfoFailed'));
                }
            } else {
                message.error(data.message || data.error || t('loginFailed'));
            }
        } catch {
            message.error(t('networkError'));
        } finally {
            setSubmitting(false);
        }
    };

    return (
        <AccountAccess title={t('accountSignIn')} prompt={t('loginNoAccount')}
            href={authHref('/register', redirect)} action={t('loginSignUp')}>
            <Form onFinish={onFinish} size="large" layout="vertical" requiredMark={false} scrollToFirstError={{ focus: true }}>
                <Form.Item name="username" rules={[{ required: true, message: t('loginUsernameRequired') }]}>
                    <Input name="username" aria-label={t('loginIdentifier')} prefix={<UserOutlined aria-hidden />}
                        placeholder={t('loginIdentifier')} autoComplete="username" autoCapitalize="none" spellCheck={false} />
                </Form.Item>
                <Form.Item name="password" rules={[{ required: true, message: t('loginPasswordRequired') }]}>
                    <Input.Password name="password" aria-label={t('password')} prefix={<LockOutlined aria-hidden />}
                        placeholder={t('password')} autoComplete="current-password" />
                </Form.Item>
                <Button type="primary" htmlType="submit" block loading={submitting}>
                    {t('loginSubmit')}
                </Button>
            </Form>
        </AccountAccess>
    );
}
