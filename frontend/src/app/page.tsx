'use client';

import React, { useCallback, useEffect, useRef, useState, Suspense } from 'react';
import { Empty, Button, Alert } from 'antd';
import { AppstoreOutlined, ArrowUpOutlined, CloudDownloadOutlined, RobotOutlined, UnorderedListOutlined } from '@ant-design/icons';
import { useSearchParams } from 'next/navigation';
import Link from 'next/link';
import MovieCard from '@/components/MovieCard';
import { MovieCardData, MovieHeroData } from '@/types';
import FilmSpotlight from '@/components/FilmSpotlight';
import FilmShelf from '@/components/FilmShelf';
import FilmFavorites from '@/components/FilmFavorites';
import styles from './Catalog.module.css';
import { api, apiJson, ApiError, timedReadSignal } from '@/lib/api';
import { useTranslation } from 'react-i18next';
import CatalogFilters from './CatalogFilters';

interface PaginatedResult<T> {
  records: T[];
  total: number;
  current: number;
  size: number;
  pages: number;
}

const MovieGrid = ({ params, highlightKeyword }: { params: URLSearchParams; highlightKeyword?: string }) => {
  const { t, i18n } = useTranslation();
  const [movies, setMovies] = useState<MovieCardData[]>([]);
  const [loading, setLoading] = useState(true);
  const [hasMore, setHasMore] = useState(true);
  const [page, setPage] = useState(0);
  const [total, setTotal] = useState(0);
  const [failed, setFailed] = useState(false);
  const activeRequest = useRef<AbortController | null>(null);
  const [compact, setCompact] = useState(() => {
    try { return localStorage.getItem('film-layout') === 'list'; } catch { return false; }
  });
  const chooseLayout = (list: boolean) => {
    setCompact(list);
    try { localStorage.setItem('film-layout', list ? 'list' : 'posters'); } catch { /* This visit only. */ }
  };
  const pageSize = 30;

  const paramString = params.toString();

  const loadMovies = useCallback(async (p: number = 1) => {
    // A synchronous guard also covers repeated clicks before React re-renders.
    if (activeRequest.current) return;
    const controller = new AbortController();
    activeRequest.current = controller;
    setLoading(true);
    setFailed(false);
    try {
      const query = new URLSearchParams(paramString);
      query.set('page', String(p));
      query.set('size', String(pageSize));
      query.set('view', 'card');
      const res = await api(`/api/movies/list?${query.toString()}`, { signal: controller.signal });
      if (!res.ok) throw new Error(`Movie list request failed: ${res.status}`);
      const data: PaginatedResult<MovieCardData> = await res.json();
      if (controller.signal.aborted) return;
      if (!Array.isArray(data.records) || !Number.isSafeInteger(data.total) || data.total < 0) {
        throw new Error('Invalid movie list');
      }
      const records = data.records;
      setMovies(prev => p === 1 ? records : Array.from(new Map([...prev, ...records].map(movie => [movie.id, movie])).values()));
      setHasMore(p * pageSize < data.total);
      setPage(p);
      setTotal(data.total);
    } catch (err) {
      if (!controller.signal.aborted) {
        console.error(err);
        setFailed(true);
      }
    } finally {
      if (activeRequest.current === controller) {
        activeRequest.current = null;
        if (!controller.signal.aborted) setLoading(false);
      }
    }
  }, [paramString]);

  useEffect(() => {
    void loadMovies(1);
    return () => {
      activeRequest.current?.abort();
      activeRequest.current = null;
    };
  }, [loadMovies]);

  const retryNotice = failed ? (
    <Alert
      type="error"
      showIcon
      title={t('moviesLoadFailed')}
      action={<Button onClick={() => loadMovies(page + 1)}>{t('retry')}</Button>}
    />
  ) : null;

  if (loading && movies.length === 0) return <div className="film-grid" role="status" aria-label={t('loading')}>
    {Array.from({ length: 6 }, (_, index) => <div key={index} className={styles.skeleton} />)}
  </div>;
  if (failed && movies.length === 0) return retryNotice;
  const continueSearch = highlightKeyword && (
    <nav className={styles.continueSearch} aria-label={t('filmTools.continue')}>
      <Link href={'/resource-search?' + new URLSearchParams({ q: highlightKeyword })} prefetch={false}>
        <CloudDownloadOutlined aria-hidden />{t('navSearchResources')}
      </Link>
      <Link href={'/ai-assistant?' + new URLSearchParams({ q: highlightKeyword })} prefetch={false}>
        <RobotOutlined aria-hidden />{t('filmTools.ask')}
      </Link>
    </nav>
  );
  if (movies.length === 0) return (
    <div className="flex flex-col items-center gap-4 py-12">
      <Empty
        description={
          highlightKeyword
            ? <span>{t('noResultsFor')} “<strong>{highlightKeyword}</strong>”</span>
            : t('noMoviesFound')
        }
      />
      <p className="text-[var(--muted)]">{t('library.noMatches')}</p>
      {continueSearch}
    </div>
  );

  return (
    <div>
      <div className={styles.resultBar}>
        <span role="status">{t('library.results', { total: total.toLocaleString(i18n.language) })}</span>
        {continueSearch}
        <div className={styles.layoutChoice} role="group" aria-label={t('library.density')}>
          <button type="button" aria-pressed={!compact} onClick={() => chooseLayout(false)}
            aria-label={t('library.posters')} title={t('library.posters')}><AppstoreOutlined aria-hidden /></button>
          <button type="button" aria-pressed={compact} onClick={() => chooseLayout(true)}
            aria-label={t('library.compact')} title={t('library.compact')}><UnorderedListOutlined aria-hidden /></button>
        </div>
      </div>
      <FilmFavorites ids={movies.map(movie => movie.id)}>
        <div className="film-grid" data-compact={compact} aria-busy={loading}>
          {movies.map((movie, index) => (
            <MovieCard key={movie.id} movie={movie} highlightKeyword={highlightKeyword} sort={params.get('sort')?.toLowerCase()} priority={index < 2} />
          ))}
        </div>
      </FilmFavorites>
      {retryNotice && <div className="mt-6">{retryNotice}</div>}
      {(hasMore || movies.length >= pageSize) && (
        <div className={styles.paging}>
          <span role="status">{t('library.progress', {
            loaded: movies.length.toLocaleString(i18n.language), total: total.toLocaleString(i18n.language),
          })}</span>
          {hasMore && !failed && <Button size="large" className="!min-h-11 !px-8" loading={loading}
            onClick={() => loadMovies(page + 1)}>{t('loadMore')}</Button>}
          <a href="#page-content"><ArrowUpOutlined aria-hidden />{t('library.top')}</a>
        </div>
      )}
    </div>
  );
};

interface HomeCatalog {
  recentHot: PaginatedResult<MovieHeroData>;
  mv: PaginatedResult<MovieCardData>;
  tv: PaginatedResult<MovieCardData>;
  ac: PaginatedResult<MovieCardData>;
}

const validHomePage = (page: PaginatedResult<MovieCardData> | null, size: number) =>
  page && Array.isArray(page.records) && page.records.length <= size && page.current === 1 && page.size === size
  && Number.isSafeInteger(page.total) && page.total >= 0 && page.pages === Math.ceil(page.total / size)
  && page.records.every(movie => movie && typeof movie.id === 'string');

const HomeLanding = () => {
  const { t } = useTranslation();
  const [catalog, setCatalog] = useState<HomeCatalog | null>(null);
  const [loading, setLoading] = useState(true);
  const [failure, setFailure] = useState<'moviesLoadFailed' | 'moviesLoadTimeout'>();
  const activeRequest = useRef<AbortController | null>(null);
  const load = useCallback(async () => {
    if (activeRequest.current) return;
    const controller = new AbortController();
    activeRequest.current = controller;
    setLoading(true);
    setFailure(undefined);
    const signal = timedReadSignal(controller.signal);
    try {
      const result = await apiJson<HomeCatalog>('/api/movies/home', { signal });
      if (!result || !validHomePage(result.recentHot, 8) || !validHomePage(result.mv, 30)
        || !validHomePage(result.tv, 30) || !validHomePage(result.ac, 30)) throw new Error('Invalid home catalog response');
      if (!controller.signal.aborted) setCatalog(result);
    } catch (error) {
      if (!controller.signal.aborted) {
        const timeout = signal.aborted || (error instanceof ApiError && error.status === 504);
        setFailure(timeout ? 'moviesLoadTimeout' : 'moviesLoadFailed');
      }
    } finally {
      if (activeRequest.current === controller) {
        activeRequest.current = null;
        if (!controller.signal.aborted) setLoading(false);
      }
    }
  }, []);

  useEffect(() => {
    void load();
    return () => { activeRequest.current?.abort(); activeRequest.current = null; };
  }, [load]);

  return (
    <>
      <h1 className="sr-only">{t('siteTitle')}</h1>
      {loading && (
        <div className={styles.stagePlaceholder} role="status" aria-label={t('loading')}>
          <div className={styles.placeholderCopy} aria-hidden><i /><i /><i /></div>
          <div className={styles.placeholderPoster} aria-hidden />
        </div>
      )}
      {failure && <Alert className="mb-6" type="error" showIcon title={t(failure)}
        action={<Button onClick={() => { void load(); }}>{t('retry')}</Button>} />}
      {catalog && <FilmFavorites ids={[...catalog.mv.records, ...catalog.tv.records, ...catalog.ac.records].map(movie => movie.id)}>
        <FilmSpotlight movies={catalog.recentHot.records} />
        {(['mv', 'tv', 'ac'] as const).map(category => (
          <FilmShelf key={category} category={category} movies={catalog[category].records} />
        ))}
        {!catalog.recentHot.records.length && !catalog.mv.records.length && !catalog.tv.records.length
          && !catalog.ac.records.length && <Empty className="py-20" description={t('noMoviesFound')} />}
      </FilmFavorites>}
    </>
  );
};

const HomePageContent = () => {
  const { t } = useTranslation();
  const searchParams = useSearchParams();
  const category = searchParams.get('category');
  const keyword = searchParams.get('keyword');
  if (!category && !keyword && !['genre', 'language', 'region', 'year'].some(key => searchParams.get(key))) {
    return <HomeLanding />;
  }

  const categoryName = { mv: t('movies'), tv: t('tvShows'), ac: t('anime') }[category || ''];
  return (
    <div className={styles.results}>
      <h1 className="page-title">{keyword ? t('searchTitle') + ' “' + keyword + '”' : categoryName || t('filmLibrary')}</h1>
      <CatalogFilters key={category || 'search'} category={category} />
      {/* A query owns its own page cursor, data and pending requests. */}
      <MovieGrid key={searchParams.toString()} params={new URLSearchParams(searchParams.toString())} highlightKeyword={keyword || undefined} />
    </div>
  );
};

export default function Home() {
  return (
    <main className="page-frame min-h-[65vh] pt-3 pb-12 sm:pt-6 sm:pb-16">
      <Suspense fallback={<div className={styles.stagePlaceholder} aria-hidden><div className={styles.placeholderCopy}><i /><i /><i /></div><div className={styles.placeholderPoster} /></div>}>
        <HomePageContent />
      </Suspense>
    </main>
  );
}
