'use client';

import React, { useCallback, useEffect, useRef, useState, Suspense } from 'react';
import { Typography, Spin, Row, Col, Empty, Button, Carousel, Tag, Alert } from 'antd';
import { DownOutlined, FilterOutlined, FireFilled, RightOutlined, StarFilled, UpOutlined } from '@ant-design/icons';
import { useSearchParams, useRouter } from 'next/navigation';
import MovieCard from '@/components/MovieCard';
import { MovieCardData, MovieHeroData } from '@/types';
import Link from 'next/link';
import { api } from '@/lib/api';
import { useTranslation } from 'react-i18next';

const { Title } = Typography;

const sorts = [
  { labelKey: 'latest', value: 'time' },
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
  <div className="flex gap-1 sm:gap-2 items-start mb-2 sm:mb-3 text-xs sm:text-sm">
    <span className="text-gray-500 font-medium min-w-[48px] sm:min-w-[64px] shrink-0 pt-0.5">{label}</span>
    <div className="flex flex-wrap gap-2">
      {options.map((opt) => {
        const isSelected = (!value && opt.value === null) || value === opt.value;
        return (
          <span
            key={opt.value || '__all__'}
            onClick={() => onChange(opt.value)}
            className={`px-3 py-1 rounded cursor-pointer transition-colors ${isSelected ? 'bg-zinc-800 text-white font-bold dark:bg-white dark:text-zinc-900' : 'text-gray-600 hover:text-blue-600 dark:text-gray-400 dark:hover:text-white'}`}
          >
            {opt.label}
          </span>
        );
      })}
    </div>
  </div>
);

const compactNumber = (value: number) => {
  if (value >= 10000) return `${(value / 10000).toFixed(1)}万`;
  if (value >= 1000) return `${(value / 1000).toFixed(1)}千`;
  return String(Math.round(value * 10) / 10);
};

const RecentHotCarousel = ({ movies, loading }: { movies: MovieHeroData[]; loading: boolean }) => {
  const { t } = useTranslation();

  if (loading) {
    return <div className="mb-10 h-[300px] sm:h-[360px] animate-pulse rounded-3xl bg-gray-200 dark:bg-zinc-900" />;
  }
  if (movies.length === 0) return null;

  return (
    <section className="mb-10 min-w-0 max-w-full overflow-hidden" aria-labelledby="recent-hot-title">
      <div className="mb-4 flex items-end justify-between gap-4">
        <div>
          <Title id="recent-hot-title" level={2} className="!mb-1 !text-xl sm:!text-2xl">
            <FireFilled className="mr-2 text-orange-500" />
            {t('recentHot')}
          </Title>
          <p className="m-0 text-xs text-gray-500 sm:text-sm dark:text-gray-400">{t('recentHotHint')}</p>
        </div>
        <Link href="/hot" className="shrink-0 text-sm text-blue-600 hover:text-blue-500 dark:text-blue-400">
          {t('viewHot')} <RightOutlined className="text-xs" />
        </Link>
      </div>

      <Carousel
        autoplay={movies.length > 1}
        autoplaySpeed={5000}
        arrows={movies.length > 1}
        dots={movies.length > 1}
        pauseOnHover
        className="max-w-full overflow-hidden rounded-3xl shadow-xl"
      >
        {movies.map((movie, index) => {
          const heat = Math.max(movie.popularity || 0, Number(movie.tmdbPopularity || 0));
          const score = Math.max(movie.doubanScore || 0, movie.imdbScore || 0, movie.tmdbVoteAverage || 0);
          return (
            <div key={movie.id}>
              <Link href={`/movie/${movie.id}`} className="group block">
                <article className="relative h-[400px] w-full max-w-full overflow-hidden rounded-3xl bg-white transition-colors sm:h-[360px] dark:bg-zinc-950">
                  <div
                    className="absolute inset-0 scale-105 bg-cover bg-center opacity-25 blur-xl transition-transform duration-700 group-hover:scale-110 dark:opacity-45"
                    style={{ backgroundImage: `url(${movie.posterUrl || '/poster-placeholder.svg'})` }}
                  />
                  <div className="absolute inset-0 bg-gradient-to-r from-white via-white/85 to-white/30 dark:from-black dark:via-black/85 dark:to-black/30" />
                  <div className="absolute inset-0 bg-gradient-to-t from-white/80 via-transparent to-transparent dark:from-black/80" />

                  <div className="relative z-10 flex h-full min-w-0 items-center gap-5 px-5 py-6 sm:gap-10 sm:px-10 sm:py-7 lg:px-14">
                    <img
                      src={movie.posterUrl || '/poster-placeholder.svg'}
                      alt={movie.titleCn}
                      loading={index === 0 ? 'eager' : 'lazy'}
                      decoding="async"
                      fetchPriority={index === 0 ? 'high' : undefined}
                      className="!hidden h-[280px] w-[187px] shrink-0 rounded-xl object-cover shadow-2xl ring-1 ring-zinc-900/10 transition-transform duration-500 group-hover:scale-[1.03] sm:!block dark:ring-white/20"
                    />
                    <div className="min-w-0 max-w-3xl text-zinc-900 dark:text-white">
                      <div className="mb-2 flex flex-wrap items-center gap-2 text-xs sm:mb-3 sm:text-sm">
                        <span className="rounded-full bg-orange-500/90 px-3 py-1 font-semibold text-white">{t('recentHotBadge')}</span>
                        {movie.category && (
                          <span className="rounded-full border border-zinc-300 bg-zinc-900/5 px-3 py-1 backdrop-blur dark:border-white/20 dark:bg-white/10">
                            {movie.category === 'mv' ? t('movies') : movie.category === 'tv' ? t('tvShows') : t('anime')}
                          </span>
                        )}
                      </div>
                      <h2 className="mb-1 line-clamp-2 text-xl font-bold leading-tight drop-shadow sm:text-4xl lg:text-5xl">{movie.titleCn}</h2>
                      <p className="mb-3 truncate text-sm text-zinc-600 sm:mb-4 sm:text-base dark:text-white/65">
                        {[movie.titleEn, movie.year, movie.regions?.slice(0, 2).join('/')].filter(Boolean).join(' · ')}
                      </p>
                      <div className="mb-3 flex flex-wrap items-center gap-2 text-xs sm:mb-4 sm:gap-3 sm:text-sm">
                        {score > 0 && (
                          <span className="inline-flex items-center gap-1 font-semibold text-yellow-600 dark:text-yellow-300">
                            <StarFilled /> {score.toFixed(1)}
                          </span>
                        )}
                        {heat > 0 && (
                          <span className="inline-flex items-center gap-1 text-orange-500 dark:text-orange-300">
                            <FireFilled /> {compactNumber(heat)}
                          </span>
                        )}
                        {movie.genres?.slice(0, 3).map((genre) => (
                          <span key={genre} className="rounded border border-zinc-300 bg-zinc-900/5 px-2 py-0.5 text-zinc-700 dark:border-white/15 dark:bg-white/10 dark:text-white/80">{genre}</span>
                        ))}
                      </div>
                      {movie.summary && (
                        <p className="hidden max-w-2xl text-sm leading-6 text-zinc-600 sm:line-clamp-3 dark:text-white/70">
                          {movie.summary}
                        </p>
                      )}
                      <span className="mt-3 inline-flex items-center gap-2 whitespace-nowrap rounded-full bg-blue-600 px-4 py-2 text-sm font-semibold text-white shadow-lg transition-colors group-hover:bg-blue-500 sm:mt-4 sm:px-5">
                        {t('viewDetails')} <RightOutlined />
                      </span>
                    </div>
                  </div>
                </article>
              </Link>
            </div>
          );
        })}
      </Carousel>
    </section>
  );
};

const MovieGrid = ({ params, highlightKeyword, initialPage }: {
  params: URLSearchParams; highlightKeyword?: string; initialPage?: PaginatedResult<MovieCardData>;
}) => {
  const { t } = useTranslation();
  const [movies, setMovies] = useState<MovieCardData[]>(initialPage?.records || []);
  const [loading, setLoading] = useState(!initialPage);
  const [hasMore, setHasMore] = useState(initialPage ? initialPage.current * initialPage.size < initialPage.total : true);
  const [page, setPage] = useState(initialPage?.current || 0);
  const [total, setTotal] = useState(initialPage?.total || 0);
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
    if (!initialPage) void loadMovies(1);
    return () => {
      activeRequest.current?.abort();
      activeRequest.current = null;
    };
  }, [initialPage, loadMovies]);

  const retryNotice = failed ? (
    <Alert
      type="error"
      showIcon
      title={t('moviesLoadFailed')}
      action={<Button onClick={() => loadMovies(page + 1)}>{t('retry')}</Button>}
    />
  ) : null;

  if (loading && movies.length === 0) return <div className="flex justify-center p-20"><Spin size="large" /></div>;
  if (failed && movies.length === 0) return retryNotice;
  if (movies.length === 0) return (
    <div className="py-20">
      <Empty
        description={
          highlightKeyword
            ? <span>{t('noResultsFor')} &quot;<strong>{highlightKeyword}</strong>&quot;</span>
            : t('noMoviesFound')
        }
      />
    </div>
  );

  return (
    <div>
      {highlightKeyword && total > 0 && (
        <div className="mb-4 text-sm text-gray-600 dark:text-gray-400">
          {t('found')} <strong className="text-blue-600 dark:text-blue-400">{total}</strong> {t('resultsFor')} &quot;<strong>{highlightKeyword}</strong>&quot;
        </div>
      )}
      <Row gutter={[12, 16]} className="sm:!ml-0 sm:!mr-0">
        {movies.map(movie => (
          <Col xs={8} sm={8} md={6} lg={4} xl={4} xxl={3} key={movie.id}>
            <MovieCard movie={movie} highlightKeyword={highlightKeyword} />
          </Col>
        ))}
      </Row>
      {retryNotice && <div className="mt-6">{retryNotice}</div>}
      {hasMore && !failed && (
        <div className="text-center mt-8">
          <Button loading={loading} onClick={() => loadMovies(page + 1)}>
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
      <RecentHotCarousel movies={catalog?.recentHot.records || []} loading={loading} />
      {failed && <Alert className="mb-6" type="error" showIcon title={t('moviesLoadFailed')}
        action={<Button onClick={() => { void load(); }}>{t('retry')}</Button>} />}
      <div className="flex flex-col gap-12">
        {(['mv', 'tv', 'ac'] as const).map(category => (
          <section key={category}>
            <div className="flex items-center justify-between mb-6">
              <Title level={3} className="m-0 border-l-4 border-blue-500 pl-3">
                {t(category === 'mv' ? 'movies' : category === 'tv' ? 'tvShows' : 'anime')}
              </Title>
              <Link href={`/?category=${category}`} className="text-gray-400 hover:text-blue-400 text-sm">{t('viewAll')} &gt;</Link>
            </div>
            {catalog ? <MovieGrid params={new URLSearchParams({ category, sort: 'featured' })} initialPage={catalog[category]} />
              : loading ? <div className="flex justify-center p-20"><Spin size="large" /></div> : null}
          </section>
        ))}
      </div>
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
  const isLandingPage = !showFilters && !category && !keyword;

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

  return (
    <div className="container mx-auto px-3 sm:px-4 py-4 sm:py-8">
      {keyword && (
        <div className="mb-6 text-center">
          <Title level={3}>{t('searchTitle')}: &quot;{keyword}&quot;</Title>
        </div>
      )}

      {(showFilters || category) && (
        <div data-testid="movie-filters" className="mb-6 sm:mb-8 bg-white p-3 sm:p-4 rounded-xl border border-gray-200 shadow-sm dark:bg-[#141414] dark:border-zinc-800">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <Button
              type="text"
              size="small"
              data-testid="movie-filters-toggle"
              aria-expanded={filtersOpen}
              onClick={() => setFiltersOpen((open) => !open)}
              icon={<FilterOutlined />}
            >
              <span className="inline-flex items-center gap-2">
                {t('filters')}
                {activeFilters.length > 0 && <Tag className="!m-0" color="blue">{activeFilters.length}</Tag>}
                {filtersOpen ? <UpOutlined className="text-xs" /> : <DownOutlined className="text-xs" />}
              </span>
            </Button>

            <div className="flex items-center gap-3 sm:gap-4 text-xs sm:text-sm">
              <span className="text-gray-500 font-medium">{t('sort')}</span>
              {sorts.map(s => (
                <span
                  key={s.value}
                  data-sort={s.value}
                  onClick={() => updateParam('sort', s.value)}
                  className={`cursor-pointer ${sort === s.value ? 'text-blue-500 font-bold' : 'text-gray-600 hover:text-blue-600 dark:text-gray-400 dark:hover:text-white'}`}
                >
                  {t(s.labelKey)}
                </span>
              ))}
            </div>
          </div>

          {!filtersOpen && activeFilters.length > 0 && (
            <div data-testid="movie-filters-summary" className="mt-2 flex flex-wrap items-center gap-2">
              {activeFilters.map(item => (
                <Tag key={item.key} closable onClose={() => updateParam(item.key, null)} className="!m-0">
                  {item.label}
                </Tag>
              ))}
              <Button
                type="link"
                size="small"
                className="!px-1"
                onClick={() => router.push(category ? `/?category=${encodeURIComponent(category)}` : '/')}
              >
                {t('clearFilters')}
              </Button>
            </div>
          )}

          {filtersOpen && (
            <div className="mt-3 border-t border-gray-200 dark:border-zinc-800 pt-3">
              {!currentFilterResult ? (
                <div role="status" className="flex items-center gap-2"><Spin size="small" />{t('loading')}</div>
              ) : !filterOptions ? (
                <Alert
                  type="error"
                  showIcon
                  title={t('movieFiltersLoadFailed')}
                  action={<Button onClick={() => setFilterAttempt(attempt => attempt + 1)}>{t('retry')}</Button>}
                />
              ) : (
                <>
                  <FilterRow label={t('genre')} options={buildOptions('genres')} value={genre} onChange={(v) => updateParam('genre', v)} />
                  <FilterRow label={t('region')} options={buildOptions('regions')} value={region} onChange={(v) => updateParam('region', v)} />
                  <FilterRow label={t('language')} options={buildOptions('languages')} value={language} onChange={(v) => updateParam('language', v)} />
                  <FilterRow label={t('year')} options={buildOptions('years')} value={year} onChange={(v) => updateParam('year', v)} />
                </>
              )}
            </div>
          )}
        </div>
      )}

      {isLandingPage ? (
        <HomeLanding />
      ) : (
        <div className="min-h-[60vh]">
          {/* A query owns its own page cursor, data and pending requests. */}
          <MovieGrid key={searchParams.toString()} params={new URLSearchParams(searchParams.toString())} highlightKeyword={keyword || undefined} />
        </div>
      )}
    </div>
  );
};

export default function Home() {
  return (
    <div className="min-h-screen bg-gray-50 text-gray-900 dark:bg-[#0a0a0a] dark:text-gray-100 transition-colors">
      <Suspense fallback={<div className="flex justify-center p-20"><Spin size="large" /></div>}>
        <HomePageContent />
      </Suspense>
    </div>
  );
}
