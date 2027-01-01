'use client';

import { useTransition } from 'react';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { useTranslation } from 'react-i18next';
import { Button } from 'antd';
import { VideoCameraOutlined, ReloadOutlined } from '@ant-design/icons';

export default function PageNotice({ title, retry }: {
    title: 'library.notFound' | 'library.unavailable' | 'library.pageError';
    retry?: () => void;
}) {
    const { t } = useTranslation();
    const [pending, start] = useTransition();
    const router = useRouter();
    return (
        <main className="page-frame grid min-h-[60svh] justify-items-center content-center gap-6 text-center">
            <VideoCameraOutlined className="text-5xl text-[var(--muted)]" aria-hidden />
            <h1 className="page-title" role="alert">{t(title)}</h1>
            <div className="flex flex-wrap items-center justify-center gap-6">
                {title !== 'library.notFound' && (
                    <Button type="primary" size="large" loading={pending} icon={<ReloadOutlined />}
                        onClick={() => start(() => { if (retry) retry(); else router.refresh(); })}>
                        {t('retry')}
                    </Button>
                )}
                <Link className="py-3 font-semibold text-[var(--accent)] hover:underline" href="/">{t('library.homeLink')}</Link>
            </div>
        </main>
    );
}
