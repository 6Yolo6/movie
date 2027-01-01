'use client';

import { useEffect, useRef, useState } from 'react';
import PosterImage from '@/components/PosterImage';
import Link from 'next/link';
import { Dropdown, type MenuProps } from 'antd';
import { DownOutlined, DownloadOutlined, SearchOutlined, StarFilled, UpOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { MovieMetadata } from '@/types';
import styles from './MovieOverview.module.css';
import FavoriteButton from './FavoriteButton';

function ExpandableText({ text }: { text: string }) {
    const { t } = useTranslation();
    const [open, setOpen] = useState(false);
    const [overflows, setOverflows] = useState(false);
    const paragraph = useRef<HTMLParagraphElement>(null);

    useEffect(() => {
        const node = paragraph.current;
        if (!node || open) return;
        const measure = () => setOverflows(node.scrollHeight > node.clientHeight + 1);
        const observer = new ResizeObserver(measure);
        observer.observe(node);
        return () => observer.disconnect();
    }, [open, text]);

    return (
        <div className={styles.expandable}>
            <p ref={paragraph} className={open ? undefined : styles.clamped}>{text}</p>
            {(overflows || open) && (
                <button type="button" aria-expanded={open} onClick={() => setOpen(!open)}>
                    {open ? t('collapse') : t('expand')}
                    {open ? <UpOutlined aria-hidden /> : <DownOutlined aria-hidden />}
                </button>
            )}
        </div>
    );
}

function FilmLinks({ items, limit, field = 'keyword' }: {
    items: string[]; limit?: number; field?: 'keyword' | 'genre' | 'region' | 'language';
}) {
    const { t } = useTranslation();
    const [open, setOpen] = useState(false);
    if (!items?.length) return <>—</>;
    return (
        <div className={styles.links}>
            {(open || !limit ? items : items.slice(0, limit)).map((item, index) => (
                <Link key={index} href={`/?${field}=${encodeURIComponent(item)}`}>{item}</Link>
            ))}
            {limit && items.length > limit && (
                <button type="button" aria-expanded={open} onClick={() => setOpen(!open)}>
                    {open ? t('collapse') : `${t('expand')} (+${items.length - limit})`}
                </button>
            )}
        </div>
    );
}

export function MovieInfo({ movie }: { movie: MovieMetadata }) {
    const { t } = useTranslation();
    const [visible, setVisible] = useState(false);
    return (
        <section className={styles.credits}>
            <h2>
                <span>{t('movieInfo')}</span>
                <button type="button" aria-controls="film-credits" aria-expanded={visible} onClick={() => setVisible(!visible)}>
                    {t('movieInfo')}
                    {visible ? <UpOutlined aria-hidden /> : <DownOutlined aria-hidden />}
                </button>
            </h2>
            <dl id="film-credits" className={visible ? styles.visible : undefined}>
                <dt>{t('director')}</dt>
                <dd><FilmLinks items={movie.directors} limit={3} /></dd>
                <dt>{t('cast')}</dt>
                <dd><FilmLinks items={movie.actors} limit={6} /></dd>
                <dt>{t('region')}</dt>
                <dd><FilmLinks field="region" items={movie.regions} /></dd>
                {!!movie.languages?.length && (
                    <>
                        <dt>{t('language')}</dt>
                        <dd><FilmLinks field="language" items={movie.languages} /></dd>
                    </>
                )}
                {movie.releaseDates && (
                    <>
                        <dt>{t('releaseDate')}</dt>
                        <dd><ExpandableText text={movie.releaseDates} /></dd>
                    </>
                )}
                {movie.aliases && (
                    <>
                        <dt>{t('aliases')}</dt>
                        <dd><ExpandableText text={movie.aliases} /></dd>
                    </>
                )}
            </dl>
        </section>
    );
}

interface MovieOverviewProps {
    movie: MovieMetadata;
    searchHref?: string;
    retrySeasons?: () => void;
    seasonItems: MenuProps['items'];
}

export function MovieOverview({ movie, searchHref, seasonItems, retrySeasons }: MovieOverviewProps) {
    const { t, i18n } = useTranslation();
    const title = movie.titleCn?.trim() || movie.titleEn?.trim() || movie.id;
    const image = movie.posterUrl;
    const externalRating = movie.imdbScore > 0 ? { value: movie.imdbScore, label: 'IMDb' }
        : movie.tmdbVoteAverage && movie.tmdbVoteAverage > 0 ? { value: movie.tmdbVoteAverage, label: 'TMDB' } : null;
    const runtime = movie.runtime && /^\d+$/.test(movie.runtime) ? `${movie.runtime} ${t('minutes')}` : movie.runtime;
    const category = movie.category === 'mv' ? t('movies') : movie.category === 'tv' ? t('tvShows') : t('anime');
    const status = movie.status && (movie.status === 'ACTIVE' ? t('active') : movie.status === 'ENDED' ? t('ended') : t('cancelled'));

    return (
        <header className={styles.stage}>
            <PosterImage src={image} alt="" fill loading="eager" className={styles.wash} />
            <PosterImage src={image} alt={title} width={300} height={450} loading="eager" fetchPriority="high"
                className={styles.poster} />
            <div className={styles.description}>
                <div className={styles.identity}>
                    <h1>{title}</h1>
                    {movie.titleEn?.trim() && movie.titleEn.trim() !== title && <p>{movie.titleEn}</p>}
                    <div className={styles.facts}>
                        {[movie.year, category, runtime, status].filter(Boolean).map((fact, index) => <span key={index}>{fact}</span>)}
                    </div>
                    {(movie.doubanScore > 0 || externalRating || movie.rtScore) && (
                        <div className={styles.ratings} aria-label={t('ratings')}>
                            {movie.doubanScore > 0 && <span><StarFilled aria-hidden />{t('douban')} <strong>{movie.doubanScore}</strong></span>}
                            {externalRating && <span>{externalRating.label} <strong>{externalRating.value}</strong></span>}
                            {movie.rtScore && <span>{t('rtScore')} <strong>{movie.rtScore}</strong></span>}
                        </div>
                    )}
                </div>
                <div className={styles.story}>
                    {!!movie.genres?.length && <FilmLinks field="genre" items={movie.genres} />}
                    {movie.summary && (
                        <>
                            <h2 className="sr-only">{t('synopsis')}</h2>
                            <ExpandableText text={movie.summary} />
                        </>
                    )}
                </div>
                <div className={styles.actions}>
                    {searchHref ? (
                        <Link href={searchHref} prefetch={false}><SearchOutlined aria-hidden />{t('searchThisMovieResource')}</Link>
                    ) : (
                        <a href="#movie-resources"><DownloadOutlined aria-hidden />{t('downloadResources')}</a>
                    )}
                    <FavoriteButton movieId={movie.id} />
                    {retrySeasons && <button type="button" onClick={retrySeasons}>{t('library.seasonError')} · {t('retry')}</button>}
                    {seasonItems && seasonItems.length > 1 && (
                        <Dropdown menu={{ items: seasonItems, style: { maxHeight: '50svh', overflowY: 'auto' } }} trigger={['click']} placement="bottomLeft">
                            <button type="button" aria-haspopup="menu">
                                {movie.season ? (i18n.language === 'zh' ? `第 ${movie.season} ${t('season')}` : `${t('season')} ${movie.season}`) : t('selectSeason')}
                                <DownOutlined aria-hidden />
                            </button>
                        </Dropdown>
                    )}
                </div>
            </div>
        </header>
    );
}
