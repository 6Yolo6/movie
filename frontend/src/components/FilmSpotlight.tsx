'use client';

import { useRef, useState } from 'react';
import Link from 'next/link';
import PosterImage from '@/components/PosterImage';
import { LeftOutlined, RightOutlined, StarFilled, FireFilled } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { MovieHeroData } from '@/types';
import { homePosition, rememberHome } from './homePosition';
import styles from './FilmSpotlight.module.css';

export default function FilmSpotlight({ movies }: { movies: MovieHeroData[] }) {
  const { t } = useTranslation();
  const [index, setIndex] = useState(() => {
    const saved = homePosition().spotlight;
    return Math.max(0, movies.findIndex(movie => movie.id === saved));
  });
  const touch = useRef<{ x: number; y: number } | null>(null);
  const count = movies.length;
  if (!count) return null;
  const active = index % count;
  const movie = movies[active];
  const previous = (active + count - 1) % count;
  const next = (active + 1) % count;
  const poster = movie.posterUrl;
  const title = movie.titleCn?.trim() || movie.titleEn?.trim() || movie.id;
  const subtitle = movie.titleEn?.trim();
  const score = movie.doubanScore > 0 ? movie.doubanScore : movie.imdbScore > 0 ? movie.imdbScore : movie.tmdbVoteAverage || 0;
  const source = score === movie.doubanScore ? t('doubanRating') : score === movie.imdbScore ? 'IMDb' : 'TMDB';
  const category = { mv: t('movies'), tv: t('tvShows'), ac: t('anime') }[movie.category];
  const href = '/movie/' + encodeURIComponent(movie.id);
  const select = (slot: number) => {
    setIndex(slot);
    rememberHome({ spotlight: movies[slot].id, shelf: undefined });
  };
  const rememberFilm = () => rememberHome({ spotlight: movie.id, shelf: undefined });
  const preview = (slot: number, position: string) => (
    <button type="button" className={position} onClick={() => select(slot)}
      aria-label={t('showFilm', { title: movies[slot].titleCn || movies[slot].titleEn || movies[slot].id })}>
      <PosterImage src={movies[slot].posterUrl} alt="" width={320} height={480} />
    </button>
  );

  return (
    <section className={styles.stage} tabIndex={0} aria-label={t('recentHot')} data-testid="film-spotlight"
      onKeyDown={event => {
        if (event.altKey || event.metaKey || event.ctrlKey) return;
        if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
          event.preventDefault();
          select(event.key === 'ArrowLeft' ? previous : next);
        }
      }}
      onTouchStart={event => {
        const first = event.touches[0];
        touch.current = event.touches.length === 1 ? { x: first.clientX, y: first.clientY } : null;
      }}
      onTouchCancel={() => { touch.current = null; }}
      onTouchEnd={event => {
        if (!touch.current) return;
        const dx = event.changedTouches[0].clientX - touch.current.x;
        const dy = event.changedTouches[0].clientY - touch.current.y;
        touch.current = null;
        if (Math.abs(dx) > 45 && Math.abs(dx) > Math.abs(dy) * 1.5) select(dx < 0 ? next : previous);
      }}>
      <PosterImage src={poster} alt="" fill className={styles.ambient} loading="eager" />
      <div className={styles.copy}>
        <div className={styles.trend} title={t('recentHotHint')}>
          <FireFilled aria-hidden /> {t('recentHotBadge')}
        </div>
        <div aria-live="polite" aria-atomic="true">
          <h2 title={title}>{title}</h2>
          {subtitle && title.trim() !== subtitle && <p className={styles.subtitle}>{subtitle}</p>}
          <div className={styles.meta}>
            {score > 0 && <strong title={source}><StarFilled aria-hidden /> {score.toFixed(1)} <small>{source}</small></strong>}
            {movie.year > 0 && <span>{movie.year}</span>}
            {category && <span>{category}</span>}
            {!!movie.genres?.length && <span>{movie.genres.slice(0, 3).join(' / ')}</span>}
          </div>
        </div>
        {movie.summary && <p className={styles.summary}>{movie.summary}</p>}
        <div className={styles.actions}>
          <Link prefetch={false} href={href} onNavigate={rememberFilm} className={styles.details}>{t('viewDetails')} <RightOutlined aria-hidden /></Link>
          <Link href="/hot" className={styles.rank}>{t('viewHot')} <RightOutlined aria-hidden /></Link>
        </div>
      </div>
      <div className={styles.gallery}>
        <div className={styles.stack}>
          {count > 2 && preview(previous, styles.left)}
          {count > 1 && preview(next, styles.right)}
          <Link prefetch={false} href={href} onNavigate={rememberFilm} aria-label={title} className={styles.front}>
            <PosterImage src={poster} width={384} height={576} alt="" fetchPriority="high" loading="eager" />
          </Link>
        </div>
        {count > 1 && (
          <div className={styles.controls}>
            <button type="button" onClick={() => select(previous)} aria-label={t('prevMovie')}><LeftOutlined aria-hidden /></button>
            <span aria-hidden><b>{active + 1}</b> / {count}</span>
            <button type="button" onClick={() => select(next)} aria-label={t('nextMovie')}><RightOutlined aria-hidden /></button>
          </div>
        )}
      </div>
    </section>
  );
}
