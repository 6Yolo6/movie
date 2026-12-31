'use client';

import Link from 'next/link';
import { useTranslation } from 'react-i18next';
import styles from './MovieShortcuts.module.css';

type Source = 'movies' | 'audit' | 'automation' | 'detail' | 'source';

export function readMovieId(params: Pick<URLSearchParams, 'getAll'>) {
    const values = params.getAll('movieId');
    if (!values.length) return undefined;
    const id = values[0].trim();
    // An ambiguous scope must never fall back to the first film or the entire library.
    return values.length === 1 && id && id.length <= 128 && !/[\\/\u0000-\u001f]/.test(id)
        && id !== '.' && id !== '..' ? id : null;
}

export default function MovieShortcuts({ movieId, from }: { movieId: string; from: Source }) {
    const { t } = useTranslation();
    const id = encodeURIComponent(movieId);
    return (
        <div className={styles.links} data-film-links={movieId} onDoubleClick={event => event.stopPropagation()}>
            {from === 'automation' && <Link prefetch={false} href={'/movie/' + id}>{t('viewDetails')}</Link>}
            {from !== 'movies' && <Link prefetch={false} href={'/admin/movies?movieId=' + id}>{t('filmTools.metadata')}</Link>}
            {from !== 'audit' && <Link prefetch={false} href={'/admin/audit?movieId=' + id}>{t('filmTools.resources')}</Link>}
            {from !== 'automation' && <Link prefetch={false} href={'/admin/automation?movieId=' + id}>{t('filmTools.workflow')}</Link>}
            <Link prefetch={false} href={'/admin/resource-hub?tab=tasks&movieId=' + id}>{t('filmTools.tasks')}</Link>
        </div>
    );
}
