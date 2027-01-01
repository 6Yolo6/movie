'use client';

import React, { useState, useEffect, useMemo, useRef } from 'react';
import { Alert, Button, Spin, Empty, Segmented } from 'antd';
import { FireOutlined, HeartFilled } from '@ant-design/icons';
import { api, readApiError } from '@/lib/api';
import { HotItem } from '@/types';
import MovieCard from '@/components/MovieCard';
import FilmFavorites from '@/components/FilmFavorites';
import { useRouter, useSearchParams } from 'next/navigation';
import styles from './Hot.module.css';
import { useTranslation } from 'react-i18next';

type Period = 'day' | 'week' | 'month' | 'all';
type HotMode = 'favorite' | 'tmdb';

export default function HotPage() {
    return <React.Suspense fallback={<main className="page-frame min-h-[60vh]" aria-busy />}><Ranking /></React.Suspense>;
}

function Ranking() {
    const params = useSearchParams();
    const router = useRouter();
    const mode: HotMode = params.get('mode') === 'tmdb' ? 'tmdb' : 'favorite';
    const period = params.get('period') || 'all';
    const selected: Period = period === 'month' || period === 'week' || period === 'day' ? period : 'all';
    const change = (param: 'mode' | 'period', value: string) => {
        const next = new URLSearchParams(params);
        if (value === 'all' || value === 'favorite') next.delete(param);
        else next.set(param, value);
        router.push(next.size ? '/hot?' + next : '/hot', { scroll: false });
    };
    const [refresh, setRefresh] = useState(0);
    const { t, i18n } = useTranslation();
    const tRef = useRef(t);
    useEffect(() => { tRef.current = t; }, [t]);
    const query = mode === 'tmdb'
        ? '/api/favorites/tmdb-hot?limit=30&view=card'
        : '/api/favorites/hot?period=' + selected + '&limit=30&view=card';
    const request = useMemo(() => ({ query, refresh }), [query, refresh]);
    const [snapshot, setSnapshot] = useState<{
        request: typeof request | null;
        items: HotItem[];
        error: string | null;
    }>({ request: null, items: [], error: null });
    // Derive loading immediately; a new query never displays the old ranking.
    const items = snapshot.request?.query === query ? snapshot.items : [];
    const loading = snapshot.request !== request;
    const error = snapshot.request === request ? snapshot.error : null;

    useEffect(() => {
        const controller = new AbortController();
        let active = true;
        const fail = (error: string) => {
            if (active) setSnapshot(previous => ({ request,
                items: previous.request?.query === request.query ? previous.items : [], error }));
        };
        void (async () => {
            try {
                const response = await api(request.query, { signal: controller.signal });
                if (!response.ok) {
                    fail(await readApiError(response, tRef.current('hotLoadFailed')));
                    return;
                }
                const items: HotItem[] = await response.json();
                if (!Array.isArray(items)) throw new Error('Invalid ranking');
                if (active) setSnapshot({ request, items, error: null });
            } catch {
                fail(tRef.current('networkError'));
            }
        })();
        // Guard even when a transport ignores abort or JSON parsing finishes late.
        return () => { active = false; controller.abort(); };
    }, [request]);

    const periodOptions = [
        { label: t('hotAll'), value: 'all' },
        { label: t('hotMonth'), value: 'month' },
        { label: t('hotWeek'), value: 'week' },
        { label: t('hotDay'), value: 'day' },
    ];

    const modeOptions = [
        { label: t('hotByFavorites'), value: 'favorite', icon: <HeartFilled aria-hidden /> },
        { label: t('hotByTmdb'), value: 'tmdb', icon: <FireOutlined aria-hidden /> },
    ];

    return (
        <main className="page-frame py-6 sm:py-10">
            <h1 className="page-title">{t('hotTitle')}</h1>
            <div className={styles.switches}>
                <Segmented options={modeOptions} value={mode} onChange={val => change('mode', val)} size="large" />
                {mode === 'favorite' && (
                    <Segmented options={periodOptions} value={selected} onChange={val => change('period', val)} size="large" />
                )}
            </div>
            {error && <Alert className="!mb-4" type="error" showIcon title={error}
                action={<Button onClick={() => setRefresh(value => value + 1)}>{t('retry')}</Button>} />}
            <Spin spinning={loading}>
                {items.length === 0 && !loading && !error ? (
                    <Empty className="py-20" description={t('hotEmpty')} image={Empty.PRESENTED_IMAGE_SIMPLE}>
                        {mode === 'favorite' && <Button onClick={() => change(selected === 'all' ? 'mode' : 'period', selected === 'all' ? 'tmdb' : 'all')}>
                            {t(selected === 'all' ? 'hotByTmdb' : 'hotAll')}
                        </Button>}
                    </Empty>
                ) : (
                    <FilmFavorites ids={items.map(item => item.movie.id)}>
                    <ol className={`${styles.ranking} film-grid`} aria-label={t('hotTitle')}>
                        {items.map((item, idx) => (
                            <li key={item.movie.id} className={styles.rankingItem}>
                                <span className={styles.rankBadge} aria-label={`${t('rank')} ${idx + 1}`}>
                                    {idx + 1}
                                </span>
                                <MovieCard movie={item.movie} priority={idx < 2} note={Number.isFinite(item.favoriteCount) && (
                                    mode === 'tmdb'
                                        ? <><FireOutlined aria-hidden />{t('library.heat', { value: item.favoriteCount.toLocaleString(i18n.language, { maximumFractionDigits: 1 }) })}</>
                                        : <><HeartFilled aria-hidden />{t('library.ranking', { count: item.favoriteCount })}</>
                                )} />
                            </li>
                        ))}
                    </ol>
                    </FilmFavorites>
                )}
            </Spin>
        </main>
    );
}
