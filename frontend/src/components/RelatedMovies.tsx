'use client';

import { useEffect, useState } from 'react';
import PosterImage from './PosterImage';
import { StarFilled } from '@ant-design/icons';
import Link from 'next/link';
import { Alert, Button, Skeleton } from 'antd';
import { useTranslation } from 'react-i18next';
import { api } from '@/lib/api';

interface RelatedMovie {
    id: string; titleCn?: string; titleEn?: string; year?: number;
    posterUrl?: string; genres?: string[]; rating?: number;
}

export default function RelatedMovies({ movieId }: { movieId: string }) {
    const { t } = useTranslation();
    const [attempt, setAttempt] = useState(0);
    const [result, setResult] = useState<{ id: string; movies: RelatedMovie[]; error: boolean } | null>(null);
    useEffect(() => {
        const controller = new AbortController();
        setResult(null);
        void (async () => {
            try {
                const response = await api(`/api/movies/${encodeURIComponent(movieId)}/recommendations`, { signal: controller.signal });
                if (!response.ok) throw new Error('Recommendations unavailable');
                const movies = await response.json();
                if (!Array.isArray(movies)) throw new Error('Invalid recommendations');
                if (!controller.signal.aborted) setResult({ id: movieId, movies, error: false });
            } catch {
                if (!controller.signal.aborted) setResult({ id: movieId, movies: [], error: true });
            }
        })();
        return () => controller.abort();
    }, [movieId, attempt]);
    const current = result?.id === movieId ? result : null;
    return (
        <section className="mt-12" aria-label={t('relatedMovies')} data-testid="related-movies" aria-busy={!current}>
            <h2 className="mb-5 text-[clamp(21px,2vw,28px)] font-semibold tracking-tight">{t('relatedMovies')}</h2>
            {!current ? <Skeleton active paragraph={{ rows: 3 }} /> : current.error ? (
                <Alert type="warning" title={t('relatedMoviesFailed')}
                    action={<Button className="min-h-11" onClick={() => setAttempt(value => value + 1)}>{t('retry')}</Button>} />
            ) : current.movies.length === 0 ? (
                <p className="text-sm text-[var(--muted)]">{t('noRelatedMovies')}</p>
            ) : (
                <div className="film-grid xl:!grid-cols-8">
                    {current.movies.map(movie => {
                        const title = movie.titleCn || movie.titleEn || movie.id;
                        return (
                            <Link key={movie.id} href={`/movie/${encodeURIComponent(movie.id)}`} target="_blank" rel="noopener noreferrer"
                                className="group min-w-0 rounded-[14px]" title={title}>
                                <div className="relative aspect-[2/3] overflow-hidden rounded-[14px] bg-[var(--soft)]">
                                    <PosterImage src={movie.posterUrl} alt="" fill loading="lazy"
                                        className="object-cover motion-safe:transition-transform motion-safe:duration-300 motion-safe:group-hover:scale-105" />
                                    {!!movie.rating && (
                                        <span className="absolute bottom-2 right-2 inline-flex items-center gap-1 rounded-lg bg-black/75 px-2 py-1 text-xs font-semibold tabular-nums text-white">
                                            <StarFilled aria-hidden className="text-[#ffda82]" />{movie.rating.toFixed(1)}
                                        </span>
                                    )}
                                </div>
                                <p className="mt-2 mb-0.5 truncate font-semibold text-foreground group-hover:text-[var(--accent)]">{title}</p>
                                <p className="m-0 truncate text-sm text-[var(--muted)]">{[movie.year, ...(movie.genres || []).slice(0, 2)].filter(Boolean).join(' / ')}</p>
                            </Link>
                        );
                    })}
                </div>
            )}
        </section>
    );
}
