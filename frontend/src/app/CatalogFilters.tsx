'use client';

import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Alert, Button, Spin } from 'antd';
import { CloseOutlined, DownOutlined, FilterOutlined, SearchOutlined, UpOutlined } from '@ant-design/icons';
import { useRouter, useSearchParams } from 'next/navigation';
import { useTranslation } from 'react-i18next';
import { api } from '@/lib/api';
import styles from './Catalog.module.css';

const fields = ['genre', 'region', 'language', 'year'] as const;
type Field = typeof fields[number];
type Options = Record<`${Field}s`, string[]>;
const sorts = ['time', 'updated', 'release', 'popular', 'rating', 'imdb', 'disk', 'magnet', 'featured'];

type RowProps = {
  field: Field;
  value: string | null;
  common: string[];
  all?: string[];
  loadAll: () => void;
  failed: boolean;
  retry: () => void;
  onChange: (value: string | null) => void;
};

function FilterRow({ field, value, common, all, loadAll, failed, retry, onChange }: RowProps) {
  const { t } = useTranslation();
  const [expanded, setExpanded] = useState(false);
  const [input, setInput] = useState('');
  const preview = useRef<HTMLDivElement>(null);
  const toggle = useRef<HTMLButtonElement>(null);
  const query = input.trim().toLowerCase();
  const open = expanded || !!query;
  const label = t(field);
  const id = 'catalog-' + field;
  const matches = query ? all?.filter(item => item.toLowerCase().includes(query)) : all;
  const favorites = value ? [value, ...common.filter(item => item !== value)] : common;

  // Let the browser fit actual translated labels. Wrapped controls must also leave the tab order.
  useLayoutEffect(() => {
    const row = preview.current;
    if (!row) return;
    const fit = () => {
      const buttons = Array.from(row.querySelectorAll('button'));
      const top = buttons[0]?.offsetTop;
      const visible = buttons.map(button => button.offsetTop === top);
      buttons.forEach((button, i) => { button.style.visibility = visible[i] ? '' : 'hidden'; });
    };
    fit();
    const observer = new ResizeObserver(fit);
    observer.observe(row);
    return () => observer.disconnect();
  }, [common, value, open, label]);

  const close = () => { setInput(''); setExpanded(false); };
  const choose = (option: string | null) => {
    if (open) toggle.current?.focus({ preventScroll: true });
    close();
    if (value !== option) onChange(option);
  };
  const choice = (option: string | null) => (
    <button type="button" key={option ?? '__all__'} aria-pressed={value === option}
      title={option ?? undefined} onClick={() => choose(option)}>{option ?? t('all')}</button>
  );

  return (
    <div className={styles.filterRow} role="group" aria-label={label} data-field={field}
      onKeyDown={event => {
        if (event.key === 'Escape' && !event.nativeEvent.isComposing) {
          event.preventDefault();
          close();
          toggle.current?.focus({ preventScroll: true });
        }
      }}>
      <span className={styles.rowLabel}>{label}</span>
      {!open ? (
        <div className={styles.preview} ref={preview}>
          {choice(null)}
          {favorites.map(choice)}
        </div>
      ) : (
        <span role="status" className={styles.count}>
          {matches ? t('catalog.count', { count: matches.length }) : failed ? '' : t('loading')}
        </span>
      )}
      <label className={styles.search}>
        <SearchOutlined aria-hidden />
        <input type="search" name={'filter-' + field} enterKeyHint="search" placeholder={t('catalog.search')}
          aria-label={t('catalog.find', { label })} value={input} autoComplete="off"
          onChange={event => {
            setInput(event.target.value);
            if (event.target.value.trim()) loadAll();
          }}
          onKeyDown={event => {
            if (event.key !== 'Enter' || event.nativeEvent.isComposing || !query) return;
            const exact = matches?.find(item => item.toLowerCase() === query);
            if (exact) choose(exact);
            else if (matches?.length === 1) choose(matches[0]);
          }} />
      </label>
      <button type="button" ref={toggle} className={styles.expand} aria-expanded={open}
        aria-controls={open ? id : undefined} aria-label={t(open ? 'catalog.collapse' : 'catalog.expand')}
        onClick={() => {
          if (open) close();
          else { setExpanded(true); loadAll(); }
        }}>
        <span>{t(open ? 'catalog.collapse' : 'catalog.expand')}</span>
        {open ? <UpOutlined aria-hidden /> : <DownOutlined aria-hidden />}
      </button>
      {open && (
        <div id={id} className={styles.allOptions} key={query}>
          {failed ? (
            <Alert type="error" showIcon title={t('movieFiltersLoadFailed')}
              action={<Button onClick={retry}>{t('retry')}</Button>} />
          ) : !matches ? <Spin size="small" /> : (
            matches.length === 0 ? <span role="status">{t('catalog.noMatch')}</span>
              : <>{!query && choice(null)}{matches.map(choice)}</>
          )}
        </div>
      )}
    </div>
  );
}

function FilterOptions({ category, update }: {
  category: string | null;
  update: (field: Field, value: string | null) => void;
}) {
  const { t } = useTranslation();
  const params = useSearchParams();
  const [common, setCommon] = useState<Options>();
  const [all, setAll] = useState<Options>();
  const [full, setFull] = useState(false);
  const [failed, setFailed] = useState(false);
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    const query = new URLSearchParams();
    if (category) query.set('category', category);
    if (!full) query.set('compact', 'true');
    api('/api/movies/filters' + (query.size ? '?' + query : ''), { signal: controller.signal })
      .then(async res => {
        if (!res.ok) throw new Error('Failed to load filters');
        const options: Options = await res.json();
        if (!fields.every(field => Array.isArray(options?.[`${field}s`]))) throw new Error('Invalid filters');
        if (!controller.signal.aborted) (full ? setAll : setCommon)(options);
      })
      .catch(() => { if (!controller.signal.aborted) setFailed(true); });
    return () => controller.abort();
  }, [category, full, attempt]);

  const retry = () => { setFailed(false); setAttempt(n => n + 1); };
  if (!common) return failed ? (
    <Alert type="error" showIcon title={t('movieFiltersLoadFailed')}
      action={<Button onClick={retry}>{t('retry')}</Button>} />
  ) : <div role="status" className={styles.loading}><Spin size="small" />{t('loading')}</div>;

  return fields.map(field => (
    <FilterRow key={field} field={field} value={params.get(field)} common={common[`${field}s`]}
      all={all?.[`${field}s`]} loadAll={() => setFull(true)} failed={failed} retry={retry}
      onChange={option => update(field, option)} />
  ));
}

export default function CatalogFilters({ category }: { category: string | null }) {
  const { t } = useTranslation();
  const params = useSearchParams();
  const router = useRouter();
  const [open, setOpen] = useState(!!category);
  const requested = params.get('sort')?.toLowerCase() || 'time';
  const sort = requested === 'recent_hot' ? 'featured' : sorts.includes(requested) ? requested : 'time';
  const sortLabel = (key: string) => t('catalog.' +
    (key === 'release' && (category === 'tv' || category === 'ac') ? 'premiere' : key));
  const active = fields.filter(field => params.get(field));
  const update = (key: string | null, value: string | null) => {
    if (key === 'sort' && value === sort) return;
    const next = new URLSearchParams(params);
    if (key === null) fields.forEach(field => next.delete(field));
    else if (value) next.set(key, value);
    else next.delete(key);
    next.delete('page');
    router.push('/?' + next, { scroll: false });
  };

  return (
    <div data-testid="movie-filters" className={styles.filters}>
      <div className={styles.toolbar}>
        <button type="button" data-testid="movie-filters-toggle" className={styles.disclosure}
          aria-expanded={open} aria-controls={open ? 'catalog-options' : undefined} onClick={() => setOpen(!open)}>
          <FilterOutlined aria-hidden />{t('filters')}
          {!!active.length && <b>{active.length}</b>}
          {open ? <UpOutlined aria-hidden /> : <DownOutlined aria-hidden />}
        </button>
        <div className={styles.sort} role="group" aria-label={t('sort')}>
          <span>{t('sort')}</span>
          {sorts.map(key => (
            <button key={key} type="button" data-sort={key} aria-pressed={sort === key}
              onClick={() => update('sort', key)}>{sortLabel(key)}</button>
          ))}
          <select aria-label={t('sort')} value={sort} onChange={event => update('sort', event.target.value)}>
            {sorts.map(key => <option key={key} value={key}>{sortLabel(key)}</option>)}
          </select>
        </div>
      </div>
      {active.length > 0 && (
        <div data-testid="movie-filters-summary" className={styles.selection}>
          {active.map(field => (
            <button key={field} type="button" aria-label={t('library.removeFilter', { field: t(field), value: params.get(field) })}
              onClick={() => update(field, null)}>
              {params.get(field)} <CloseOutlined aria-hidden />
            </button>
          ))}
          <button type="button" onClick={() => update(null, null)}>{t('clearFilters')}</button>
        </div>
      )}
      {open && (
        <div id="catalog-options" className={styles.options}>
          <FilterOptions category={category} update={update} />
        </div>
      )}
    </div>
  );
}
