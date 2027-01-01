'use client';

import React from 'react';
import { StarFilled, FireFilled } from '@ant-design/icons';
import PosterImage from '@/components/PosterImage';
import { SaveFilm } from './FilmFavorites';
import { useTranslation } from 'react-i18next';
import styles from './MovieCard.module.css';
import Link from 'next/link';
import { MovieCardData } from '@/types';

interface MovieCardProps {
    movie: MovieCardData;
    highlightKeyword?: string;
    priority?: boolean;
    sort?: string;
    onNavigate?: () => void;
    note?: React.ReactNode;
}

const HighlightText: React.FC<{ text: string; keyword?: string }> = ({ text, keyword }) => {
    if (!keyword || !text) return <>{text}</>;
    const escaped = keyword.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const regex = new RegExp(`(${escaped})`, 'gi');
    const parts = text.split(regex);
    const lowerKeyword = keyword.toLowerCase();
    return (
        <>
            {parts.map((part, i) =>
                part.toLowerCase() === lowerKeyword
                    ? <mark key={i} className="bg-yellow-300/80 dark:bg-yellow-500/40 text-inherit rounded-sm px-0.5">{part}</mark>
                    : <React.Fragment key={i}>{part}</React.Fragment>
            )}
        </>
    );
};

const MovieCard: React.FC<MovieCardProps> = ({ movie, highlightKeyword, sort, priority = false, onNavigate, note }) => {
    const { t, i18n } = useTranslation();
    const title = movie.titleCn || movie.titleEn || movie.id;
    const heat = Math.max(movie.popularity || 0, Number(movie.tmdbPopularity || 0));
    const ratings = [
        { key: 'rating', value: movie.doubanScore, name: t('doubanRating') },
        { key: 'imdb', value: movie.imdbScore, name: 'IMDb' },
        { key: 'tmdb', value: movie.tmdbVoteAverage || 0, name: 'TMDB' },
    ].filter(rating => rating.value > 0 &&
        (sort === 'imdb' || sort === 'rating' ? sort === rating.key : true));
    const info = [movie.year || null, movie.regions?.[0], movie.genres?.slice(0, 2).join(' / ')].filter(Boolean).join('  /  ');

    return (
        <div className={styles.item}>
        <Link href={'/movie/' + encodeURIComponent(movie.id)} prefetch={false} className={styles.card} onNavigate={onNavigate}>
            <div className={styles.poster}>
                <PosterImage
                    alt="" width={384} height={576}
                    src={movie.posterUrl}
                    loading={priority ? 'eager' : 'lazy'}
                    fetchPriority={priority ? 'high' : undefined}
                />
                {!!ratings.length && (
                    <span className={styles.score} title={ratings.map(r => r.name + ' ' + r.value.toFixed(1)).join(' / ')}>
                        <StarFilled aria-hidden /><span className="sr-only">{ratings[0].name} </span>
                        {ratings[0].value.toFixed(1)}
                    </span>
                )}
                {heat > 0 && (
                    <span className={styles.heat} title={t('filmHeat')}>
                        <FireFilled aria-hidden /><span className="sr-only">{t('filmHeat')} </span>
                        {heat.toLocaleString(i18n.language, { notation: 'compact', maximumFractionDigits: 1 })}
                    </span>
                )}
            </div>
            <div className={styles.caption}>
            <div className={styles.title} title={title}>
                <HighlightText text={title} keyword={highlightKeyword} />
            </div>
            {info && <div className={styles.info} title={info}>{info}</div>}
            {note && <div className={styles.note}>{note}</div>}
            </div>
        </Link>
        <SaveFilm id={movie.id} title={title} />
        </div>
    );
};

export default MovieCard;
