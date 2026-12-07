'use client';

import React, { useEffect, useRef, useState } from 'react';
import { App, Spin } from 'antd';
import { useRouter } from 'next/navigation';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '@/store/authStore';

export default function AdminLayout({ children }: { children: React.ReactNode }) {
    const user = useAuthStore((state) => state.user);
    const router = useRouter();
    const { message } = App.useApp();
    const { i18n } = useTranslation();
    const [hydrated, setHydrated] = useState(false);
    const redirectedRef = useRef(false);

    useEffect(() => {
        if (useAuthStore.persist.hasHydrated()) {
            queueMicrotask(() => setHydrated(true));
            return;
        }
        return useAuthStore.persist.onFinishHydration(() => {
            setHydrated(true);
        });
    }, []);

    const isAdmin = hydrated && user?.role === 'ADMIN';

    useEffect(() => {
        if (!hydrated || isAdmin || redirectedRef.current) return;
        redirectedRef.current = true;
        message.error(i18n.t('adminAccessRequired'));
        router.replace('/');
    }, [hydrated, i18n, isAdmin, message, router]);

    if (!hydrated || !isAdmin) {
        return (
            <div className="flex min-h-[60vh] items-center justify-center">
                <Spin size="large" />
            </div>
        );
    }

    return <>{children}</>;
}
