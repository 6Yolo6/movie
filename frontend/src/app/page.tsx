'use client';

import React, { useCallback, useEffect, useRef, useState, Suspense } from 'react';
import { Empty, Button, Alert } from 'antd';
import { CloudDownloadOutlined, RobotOutlined } from '@ant-design/icons';
import { useSearchParams } from 'next/navigation';
import Link from 'next/link';
import MovieCard from '@/components/MovieCard';
import { MovieCardData, MovieHeroData } from '@/types';
import FilmSpotlight from '@/components/FilmSpotlight';
import FilmShelf from '@/components/FilmShelf';
import styles from './Catalog.module.css';
import { api } from '@/lib/api';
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
      const records = data.records || [];
      setMovies(prev => p === 1 ? records : [...prev, ...records]);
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
      {continueSearch}
    </div>
  );

  return (
    <div>
      {highlightKeyword && total > 0 && (
        <div className="mb-4 flex flex-wrap items-center justify-between gap-x-4 gap-y-2 text-sm text-[var(--muted)]">
          <span role="status">
          {t('found')} <strong>{total.toLocaleString(i18n.language)}</strong> {t('resultsFor')} “{highlightKeyword}”
          </span>
          {continueSearch}
        </div>
      )}
      <div className="film-grid">
        {movies.map((movie, index) => (
          <MovieCard key={movie.id} movie={movie} highlightKeyword={highlightKeyword} sort={params.get('sort')?.toLowerCase()} priority={index < 2} />
        ))}
      </div>
      {retryNotice && <div className="mt-6">{retryNotice}</div>}
      {hasMore && !failed && (
        <div className="text-center mt-8">
          <Button size="large" className="!min-h-11 !rounded-full !px-8" loading={loading} onClick={() => loadMovies(page + 1)}>
            {t('loadMore')}
          </Button>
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
  const [failed, setFailed] = useState(false);
  const activeRequest = useRef<AbortController | null>(null);
  const load = useCallback(async () => {
    if (activeRequest.current) return;
    const controller = new AbortController();
    activeRequest.current = controller;
    setLoading(true);
    setFailed(false);
    try {
      const response = await api('/api/movies/home', { signal: controller.signal });
      if (!response.ok) throw new Error(`Home catalog request failed: ${response.status}`);
      const result: HomeCatalog = await response.json();
      if (!result || !validHomePage(result.recentHot, 8) || !validHomePage(result.mv, 30)
        || !validHomePage(result.tv, 30) || !validHomePage(result.ac, 30)) throw new Error('Invalid home catalog response');
      if (!controller.signal.aborted) setCatalog(result);
    } catch {
      if (!controller.signal.aborted) setFailed(true);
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
      {failed && <Alert className="mb-6" type="error" showIcon title={t('moviesLoadFailed')}
        action={<Button onClick={() => { void load(); }}>{t('retry')}</Button>} />}
      {catalog && <>
        <FilmSpotlight movies={catalog.recentHot.records} />
        {(['mv', 'tv', 'ac'] as const).map(category => (
          <FilmShelf key={category} category={category} movies={catalog[category].records} />
        ))}
        {!catalog.recentHot.records.length && !catalog.mv.records.length && !catalog.tv.records.length
          && !catalog.ac.records.length && <Empty className="py-20" description={t('noMoviesFound')} />}
      </>}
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
