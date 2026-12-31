'use client';

import { useState, useEffect, useCallback } from 'react';
import { Spin, Empty, Button, Alert } from 'antd';
import { HeartOutlined } from '@ant-design/icons';
import { api } from '@/lib/api';
import { FavoriteItem } from '@/types';
import { AccountGate, AccountPage } from '@/components/AccountPage';
import styles from '@/components/AccountPage.module.css';
import { useAuthStore } from '@/store/authStore';
import MovieCard from '@/components/MovieCard';
import { useTranslation } from 'react-i18next';
import Link from 'next/link';

export default function FavoritesPage() {
    const { token } = useAuthStore();
    const { t } = useTranslation();
    const [failed, setFailed] = useState(false);
    const [items, setItems] = useState<FavoriteItem[]>([]);
    const [loading, setLoading] = useState(true);
    const [total, setTotal] = useState(0);
    const [page, setPage] = useState(0);

    const fetchFavorites = useCallback(async (p: number) => {
        if (!token) return;
        setLoading(true);
        setFailed(false);
        try {
            const res = await api(`/api/favorites/mine?page=${p}&size=30`, {
                headers: { Authorization: `Bearer ${token}` },
            });
            if (res.ok) {
                const data = await res.json();
                setItems(prev => p === 1 ? data.records : [...prev, ...data.records]);
                setTotal(data.total);
                setPage(p);
            } else {
                setFailed(true);
            }
        } catch {
            setFailed(true);
        } finally {
            setLoading(false);
        }
    }, [token]);

    useEffect(() => {
        if (token) fetchFavorites(1);
        else setLoading(false);
    }, [token, fetchFavorites]);

    if (!token) {
        return (
            <AccountGate title={t('myFavorites')} leading={<HeartOutlined aria-hidden />}
                description={t('loginToViewFavorites')} href="/login?redirect=/favorites" action={t('signIn')} />
        );
    }

    return (
        <AccountPage wide title={
            <>{t('myFavorites')}{page > 0 && <span className={styles.count}>{total.toLocaleString()}</span>}</>
        }>
            <Spin spinning={loading && items.length === 0}>
                {items.length === 0 && !loading && !failed && (
                    <Empty className="py-20" description={t('noFavorites')} image={Empty.PRESENTED_IMAGE_SIMPLE}>
                        <Link className={styles.discover} href="/">{t('discoverMovies')}</Link>
                    </Empty>
                )}
                <div className="film-grid" aria-busy={loading}>
                    {items.map((item, index) => (
                        <MovieCard key={item.movie.id} movie={item.movie} priority={index < 2} />
                    ))}
                </div>
                {failed && (
                    <Alert className="!mt-6" type="error" showIcon title={t('moviesLoadFailed')}
                        action={<Button onClick={() => fetchFavorites(page + 1)}>{t('retry')}</Button>} />
                )}
                {!failed && page * 30 < total && (
                    <div className="text-center mt-8">
                        <Button onClick={() => fetchFavorites(page + 1)} loading={loading} size="large">
                            {t('loadMore')}
                        </Button>
                    </div>
                )}
            </Spin>
        </AccountPage>
    );
}
