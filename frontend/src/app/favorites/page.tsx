'use client';

import { Suspense, useEffect, useRef, useState } from 'react';
import { Spin, Empty, Button, Alert, Pagination, Popconfirm, App } from 'antd';
import { HeartFilled, HeartOutlined } from '@ant-design/icons';
import { apiJson } from '@/lib/api';
import { FavoriteItem } from '@/types';
import { AccountGate, AccountPage, useAccountHydrated } from '@/components/AccountPage';
import styles from '@/components/AccountPage.module.css';
import { useAuthStore } from '@/store/authStore';
import MovieCard from '@/components/MovieCard';
import { useTranslation } from 'react-i18next';
import Link from 'next/link';
import { useRouter, useSearchParams } from 'next/navigation';

const pageSize = 30;
type Favorites = { records: FavoriteItem[]; total: number };

function pageHref(page: number) {
    return page === 1 ? '/favorites' : '/favorites?page=' + page;
}

function SavedMovies() {
    const { t, i18n } = useTranslation();
    const { message } = App.useApp();
    const router = useRouter();
    const params = useSearchParams();
    const value = Number(params.get('page'));
    const page = Number.isInteger(value) && value > 0 && value <= 2147483647 ? value : 1;
    const [refresh, setRefresh] = useState(0);
    const [result, setResult] = useState<{ page: number; data?: Favorites; failed?: boolean }>();
    const [removing, setRemoving] = useState<string>();
    const pending = useRef<AbortController | null>(null);
    const heading = useRef<HTMLDivElement>(null);
    const current = result?.page === page ? result : undefined;
    const total = result?.data?.total;
    const retry = () => { setResult(undefined); setRefresh(n => n + 1); };

    useEffect(() => () => pending.current?.abort(), []);
    useEffect(() => {
        const controller = new AbortController();
        const query = new URLSearchParams({ page: String(page), size: String(pageSize), view: 'card' });
        apiJson<Favorites>('/api/favorites/mine?' + query, { signal: controller.signal })
            .then(data => {
                if (controller.signal.aborted) return;
                if (!Array.isArray(data.records) || !Number.isSafeInteger(data.total)) throw new Error('Invalid favorites');
                const last = Math.max(1, Math.ceil(data.total / pageSize));
                if (page > last) router.replace(pageHref(last), { scroll: false });
                else setResult({ page, data });
            })
            .catch(() => { if (!controller.signal.aborted) setResult({ page, failed: true }); });
        return () => controller.abort();
    }, [page, refresh, router]);

    const remove = async (id: string) => {
        if (pending.current) return;
        const controller = new AbortController();
        pending.current = controller;
        setRemoving(id);
        try {
            const query = new URLSearchParams({ movieId: id, favorited: 'false' });
            const state = await apiJson<{ favorited: boolean }>('/api/favorites/toggle?' + query, {
                method: 'POST', signal: controller.signal,
            });
            if (state.favorited !== false) throw new Error('Removal not confirmed');
            if (!controller.signal.aborted) message.success(t('favoriteRemoved'));
        } catch {
            if (!controller.signal.aborted) message.error(t('operationFailed'));
        } finally {
            if (!controller.signal.aborted) {
                pending.current = null;
                setRemoving(undefined);
                retry();
            }
        }
    };

    const dateFormat = new Intl.DateTimeFormat(i18n.language, { dateStyle: 'medium' });
    return (
        <AccountPage wide title={<>{t('myFavorites')}{total !== undefined && (
            <span className={styles.count}>{total.toLocaleString(i18n.language)}</span>
        )}</>}>
            <div ref={heading} tabIndex={-1}>
                {!current && <div className="grid min-h-52 place-content-center" role="status" aria-label={t('loading')}><Spin /></div>}
                {current?.failed && <Alert type="error" showIcon title={t('moviesLoadFailed')}
                    action={<Button onClick={retry}>{t('retry')}</Button>} />}
                {current?.data?.records.length === 0 && (
                    <Empty className="py-20" description={t('noFavorites')} image={Empty.PRESENTED_IMAGE_SIMPLE}>
                        <Link className={styles.discover} href="/">{t('discoverMovies')}</Link>
                    </Empty>
                )}
                <div className="film-grid" aria-busy={!current}>
                    {current?.data?.records.map(({ movie, favoritedAt }, index) => {
                        const label = t('library.unsave', { title: movie.titleCn || movie.titleEn || movie.id });
                        const date = Date.parse(favoritedAt);
                        return (
                            <article className="relative min-w-0" key={movie.id}>
                                <MovieCard movie={movie} priority={index < 2} note={Number.isFinite(date)
                                    && t('library.savedOn', { date: dateFormat.format(date) })} />
                                <Popconfirm title={label} okText={t('library.confirmRemove')} cancelText={t('cancel')} onConfirm={() => remove(movie.id)}>
                                    <Button shape="circle" type="text" icon={<HeartFilled aria-hidden />} aria-label={label} title={label}
                                        className="!absolute top-1 right-1 !bg-slate-950/80 !text-rose-300" loading={removing === movie.id}
                                        disabled={!!removing} />
                                </Popconfirm>
                            </article>
                        );
                    })}
                </div>
            </div>
            {total !== undefined && total > pageSize && (
                <Pagination align="center" className="mt-8" current={page} total={total} pageSize={pageSize}
                    responsive showSizeChanger={false} disabled={!!removing} onChange={next => {
                        router.push(pageHref(next), { scroll: false });
                        heading.current?.focus({ preventScroll: true });
                        heading.current?.scrollIntoView({ block: 'start' });
                    }} />
            )}
        </AccountPage>
    );
}

export default function FavoritesPage() {
    const { token, user } = useAuthStore();
    const { t } = useTranslation();
    const hydrated = useAccountHydrated();
    if (!hydrated) return <main className="min-h-[60svh]" aria-busy />;
    if (!token || !user) return (
        <AccountGate title={t('myFavorites')} leading={<HeartOutlined aria-hidden />}
            description={t('loginToViewFavorites')} href="/login?redirect=/favorites" action={t('signIn')} />
    );
    return (
        <Suspense fallback={<main className="min-h-[60svh]" aria-busy />}>
            <SavedMovies key={user.id} />
        </Suspense>
    );
}
