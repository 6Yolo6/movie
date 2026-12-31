'use client';

import React, { useCallback, useEffect, useRef, useState, Suspense } from 'react';
import { Spin, Empty, Button, Alert } from 'antd';
import { CloudDownloadOutlined, RobotOutlined, CloseOutlined, DownOutlined, FilterOutlined, UpOutlined } from '@ant-design/icons';
import { useSearchParams, useRouter } from 'next/navigation';
import Link from 'next/link';
import MovieCard from '@/components/MovieCard';
import { MovieCardData, MovieHeroData } from '@/types';
import FilmSpotlight from '@/components/FilmSpotlight';
import FilmShelf from '@/components/FilmShelf';
import styles from './Catalog.module.css';
import { api } from '@/lib/api';
import { useTranslation } from 'react-i18next';

const sorts = [
  { labelKey: 'latest', value: 'time' },
  { labelKey: 'featured', value: 'featured' },
  { labelKey: 'rating', value: 'rating' },
];

interface FilterOptions {
  genres: string[];
  regions: string[];
  languages: string[];
  years: string[];
}

interface PaginatedResult<T> {
  records: T[];
  total: number;
  current: number;
  size: number;
  pages: number;
}

const FilterRow = ({
  label,
  options,
  value,
  onChange,
}: {
  label: string;
  options: { label: string; value: string | null }[];
  value: string | null;
  onChange: (val: string | null) => void;
}) => (
  <div className={styles.filterRow} role="group" aria-label={label}>
    <span>{label}</span>
    <div>
      {options.map(opt => (
        <button key={opt.value || '__all__'} type="button" aria-pressed={value === opt.value}
          onClick={() => onChange(opt.value)}>
          {opt.label}
        </button>
      ))}
    </div>
  </div>
);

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
          <MovieCard key={movie.id} movie={movie} highlightKeyword={highlightKeyword} priority={index < 2} />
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
  const router = useRouter();

  const [filterResult, setFilterResult] = useState<{
    category: string | null;
    attempt: number;
    options: FilterOptions | null;
  } | null>(null);
  const [filterAttempt, setFilterAttempt] = useState(0);
  const [filtersOpen, setFiltersOpen] = useState(false);

  const category = searchParams.get('category');
  const keyword = searchParams.get('keyword');
  const genre = searchParams.get('genre');
  const region = searchParams.get('region');
  const language = searchParams.get('language');
  const year = searchParams.get('year');
  const sort = searchParams.get('sort') || 'time';

  // Do not show the previous category's options while a new request is pending.
  const currentFilterResult = filterResult?.category === category && filterResult.attempt === filterAttempt
    ? filterResult : null;
  const filterOptions = currentFilterResult?.options;
  const hasFilterResult = currentFilterResult !== null;

  const showFilters = !!category || !!keyword || !!genre || !!region || !!language || !!year;
  const isLandingPage = !showFilters;

  useEffect(() => {
    if (isLandingPage || !filtersOpen || hasFilterResult) return;
    const controller = new AbortController();
    const query = category ? `?category=${encodeURIComponent(category)}` : '';
    api(`/api/movies/filters${query}`, { signal: controller.signal })
      .then(async res => {
        if (!res.ok) throw new Error(`Movie filters request failed: ${res.status}`);
        return res.json() as Promise<FilterOptions>;
      })
      .then(options => {
        if (!controller.signal.aborted) setFilterResult({ category, attempt: filterAttempt, options });
      })
      .catch(error => {
        if (!controller.signal.aborted) {
          console.error(error);
          setFilterResult({ category, attempt: filterAttempt, options: null });
        }
      });
    return () => controller.abort();
  }, [category, filterAttempt, filtersOpen, hasFilterResult, isLandingPage]);

  const updateParam = (key: string, val: string | null) => {
    const sp = new URLSearchParams(searchParams.toString());
    if (val) sp.set(key, val);
    else sp.delete(key);
    router.push(`/?${sp.toString()}`);
  };

  const activeFilters = [
    { key: 'genre', label: genre },
    { key: 'region', label: region },
    { key: 'language', label: language },
    { key: 'year', label: year },
  ].filter((item): item is { key: string; label: string } => Boolean(item.label));

  const buildOptions = (key: keyof FilterOptions) => [
    { label: t('all'), value: null },
    ...(filterOptions?.[key] || []).map((item) => ({ label: item, value: item })),
  ];

  if (isLandingPage) return <HomeLanding />;

  const clearFilters = () => {
    const query = new URLSearchParams(searchParams.toString());
    for (const { key } of activeFilters) query.delete(key);
    router.push('/?' + query.toString());
  };

  const categoryName = { mv: t('movies'), tv: t('tvShows'), ac: t('anime') }[category || ''];
  return (
    <div className={styles.results}>
      <h1 className="page-title">{keyword ? t('searchTitle') + ' “' + keyword + '”' : categoryName || t('filmLibrary')}</h1>
      <div data-testid="movie-filters" className={styles.filters}>
        <div className={styles.toolbar}>
          <button type="button" data-testid="movie-filters-toggle" className={styles.disclosure}
            aria-expanded={filtersOpen} aria-controls={filtersOpen ? 'catalog-options' : undefined} onClick={() => setFiltersOpen(open => !open)}>
            <FilterOutlined aria-hidden /> {t('filters')}
            {!!activeFilters.length && <b>{activeFilters.length}</b>}
            {filtersOpen ? <UpOutlined aria-hidden /> : <DownOutlined aria-hidden />}
          </button>
          <div className={styles.sort} role="group" aria-label={t('sort')}>
            <span>{t('sort')}</span>
            {sorts.map(s => (
              <button key={s.value} type="button" data-sort={s.value} aria-pressed={sort === s.value}
                onClick={() => updateParam('sort', s.value)}>{t(s.labelKey)}</button>
            ))}
          </div>
        </div>
        {activeFilters.length > 0 && (
          <div data-testid="movie-filters-summary" className={styles.selection}>
            {activeFilters.map(item => (
              <button key={item.key} type="button" onClick={() => updateParam(item.key, null)}>
                {item.label} <CloseOutlined aria-hidden />
              </button>
            ))}
            <button type="button" onClick={clearFilters}>{t('clearFilters')}</button>
          </div>
        )}
        {filtersOpen && (
          <div id="catalog-options" className={styles.options}>
            {!currentFilterResult ? (
              <div role="status" className="flex items-center gap-2"><Spin size="small" />{t('loading')}</div>
            ) : !filterOptions ? (
              <Alert type="error" showIcon title={t('movieFiltersLoadFailed')}
                action={<Button onClick={() => setFilterAttempt(attempt => attempt + 1)}>{t('retry')}</Button>} />
            ) : (
              <>
                <FilterRow label={t('genre')} options={buildOptions('genres')} value={genre} onChange={v => updateParam('genre', v)} />
                <FilterRow label={t('region')} options={buildOptions('regions')} value={region} onChange={v => updateParam('region', v)} />
                <FilterRow label={t('language')} options={buildOptions('languages')} value={language} onChange={v => updateParam('language', v)} />
                <FilterRow label={t('year')} options={buildOptions('years')} value={year} onChange={v => updateParam('year', v)} />
              </>
            )}
          </div>
        )}
      </div>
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
