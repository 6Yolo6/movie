'use client';

import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import Link from 'next/link';
import { LeftOutlined, RightOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { MovieCardData } from '@/types';
import MovieCard from './MovieCard';
import { homePosition, rememberHome } from './homePosition';
import styles from './FilmShelf.module.css';

export default function FilmShelf({ category, movies }: {
  category: 'mv' | 'tv' | 'ac';
  movies: MovieCardData[];
}) {
  const { t } = useTranslation();
  const title = t({ mv: 'movies', tv: 'tvShows', ac: 'anime' }[category]);
  const rail = useRef<HTMLUListElement>(null);
  const [edges, setEdges] = useState({ start: true, end: true });
  const href = '/?category=' + category + '&sort=featured';
  const rememberShelf = (movieId?: string) => {
    const node = rail.current;
    if (!node) return;
    rememberHome({ shelf: { category, movieId, left: node.scrollLeft, top: node.getBoundingClientRect().top } });
  };

  useLayoutEffect(() => {
    const node = rail.current;
    const saved = homePosition().shelf;
    if (!node || saved?.category !== category) return;
    rememberHome({ shelf: undefined });
    const delta = node.getBoundingClientRect().top - saved.top;
    node.scrollTo({ left: saved.left, behavior: 'instant' });
    window.scrollBy({ top: delta, behavior: 'instant' });
    const index = movies.findIndex(movie => movie.id === saved.movieId);
    const link = node.children[index]?.querySelector('a');
    if (link) {
      // A new ranking or viewport width may have moved this card off screen.
      link.scrollIntoView({ block: 'nearest', inline: 'nearest', behavior: 'instant' });
      link.focus({ preventScroll: true });
    }
  }, [category, movies]);

  useEffect(() => {
    const node = rail.current;
    if (!node) return;
    const sync = () => {
      const start = node.scrollLeft <= 1;
      const end = node.scrollLeft + node.clientWidth >= node.scrollWidth - 1;
      setEdges(prev => prev.start === start && prev.end === end ? prev : { start, end });
    };
    const resize = new ResizeObserver(sync);
    resize.observe(node);
    node.addEventListener('scroll', sync);
    return () => {
      resize.disconnect();
      node.removeEventListener('scroll', sync);
    };
  }, [movies]);

  const move = (direction: number) => {
    const node = rail.current;
    if (node) node.scrollBy({ left: direction * node.clientWidth });
  };
  if (!movies.length) return null;

  return (
    <section className={styles.shelf} aria-label={title}>
      <header className={styles.heading}>
        <h2><Link href={href} onNavigate={() => rememberShelf()}>{title}</Link></h2>
        <Link className={styles.more} href={href} onNavigate={() => rememberShelf()}>{t('viewAll')} <RightOutlined aria-hidden /></Link>
        {!(edges.start && edges.end) && (
          <div className={styles.controls}>
            <button type="button" disabled={edges.start} onClick={() => move(-1)} aria-label={t('prevGroup')}>
              <LeftOutlined aria-hidden />
            </button>
            <button type="button" disabled={edges.end} onClick={() => move(1)} aria-label={t('nextGroup')}>
              <RightOutlined aria-hidden />
            </button>
          </div>
        )}
      </header>
      <ul ref={rail} className={styles.rail}>
        {movies.map(movie => (
          <li key={movie.id}><MovieCard movie={movie} onNavigate={() => rememberShelf(movie.id)} /></li>
        ))}
      </ul>
    </section>
  );
}
