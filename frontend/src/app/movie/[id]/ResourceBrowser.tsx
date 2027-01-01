'use client';

import { useEffect, useId, useState, type ReactNode } from 'react';
import dynamic from 'next/dynamic';
import { Input } from 'antd';
import { SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { ResourceLink } from '@/types';
import { groupResources } from '@/lib/resourceCategories';
import styles from './MovieDetail.module.css';

const CommentSection = dynamic(() => import('@/components/CommentSection'), { ssr: false });

type Tab = { key: string; label: string; count?: number };

// Tabs wrap instead of hiding providers behind an overflow menu on small screens.
function ResourceTabs({ label, tabs, active, select, children, secondary = false }: {
    label: string;
    tabs: Tab[];
    active: string;
    select: (key: string) => void;
    children: ReactNode;
    secondary?: boolean;
}) {
    const id = useId();
    const { t } = useTranslation();
    return (
        <>
            <div className={secondary ? styles.filters : styles.tabs} role="tablist" aria-label={label}>
                {tabs.map(({ key, label, count }, index) => (
                    <button type="button" role="tab" key={key} tabIndex={active === key ? 0 : -1}
                        id={id + key} aria-selected={active === key} aria-controls={id + 'panel'}
                        onClick={() => select(key)}
                        onKeyDown={event => {
                            let target: number;
                            switch (event.key) {
                                case 'ArrowLeft': target = (index + tabs.length - 1) % tabs.length; break;
                                case 'ArrowRight': target = (index + 1) % tabs.length; break;
                                case 'Home': target = 0; break;
                                case 'End': target = tabs.length - 1; break;
                                default: return;
                            }
                            event.preventDefault();
                            select(tabs[target].key);
                            document.getElementById(id + tabs[target].key)?.focus();
                        }}>
                        {count === undefined ? label : (
                            <span className="inline-flex items-center gap-1.5" data-resource-tab={key} data-resource-count={count}
                                aria-label={t('resourceCategoryCount', { category: label, count })}>
                                {label}<span className={styles.count}>{count}</span>
                            </span>
                        )}
                    </button>
                ))}
            </div>
            <div role="tabpanel" id={id + 'panel'} aria-labelledby={id + active} tabIndex={0}>{children}</div>
        </>
    );
}

function DiskList({ items, providers, render }: {
    items: ResourceLink[];
    providers: Record<string, string>;
    render: (items: ResourceLink[]) => ReactNode;
}) {
    const { t } = useTranslation();
    const [provider, setProvider] = useState('provider-ALL');
    const groups = new Map<string, ResourceLink[]>();
    for (const item of items) {
        const key = item.provider?.trim().toUpperCase() || 'OTHER';
        const list = groups.get(key) ?? [];
        list.push(item);
        groups.set(key, list);
    }
    if (groups.size === 0) return <p className={styles.empty}>{t('noDisk')}</p>;
    const tabs = Array.from(groups, ([key, items]) => ({ key: 'provider-' + key, label: providers[key] || key, count: items.length, items }));
    if (tabs.length > 1) tabs.unshift({ key: 'provider-ALL', label: t('all'), count: items.length, items });
    const active = tabs.find(tab => tab.key === provider) || tabs[0];
    return (
        <ResourceTabs secondary label={t('provider')} tabs={tabs} active={active.key} select={setProvider}>
            {render(active.items)}
        </ResourceTabs>
    );
}

export default function ResourceBrowser({ movieId, items, providers, renderCard }: {
    movieId: string;
    items: ResourceLink[];
    providers: Record<string, string>;
    renderCard: (item: ResourceLink) => ReactNode;
}) {
    const { t } = useTranslation();
    const [category, setCategory] = useState('');
    const [p2pType, setP2pType] = useState('');
    const [query, setQuery] = useState('');
    const [visitedComments, setVisitedComments] = useState(false);
    // Replies and moderation links can target a tab that has not been mounted yet.
    useEffect(() => {
        const followAnchor = () => {
            if (window.location.hash === '#comments') {
                setVisitedComments(true);
                setCategory('comments');
                document.getElementById('movie-resources')?.scrollIntoView({ block: 'start' });
            } else if (window.location.hash === '#movie-resources') {
                setCategory(current => current === 'comments' ? '' : current);
            }
        };
        followAnchor();
        window.addEventListener('hashchange', followAnchor);
        return () => window.removeEventListener('hashchange', followAnchor);
    }, []);

    const words = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
    const matches = words.length ? items.filter(item => {
        const provider = providers[item.provider?.trim().toUpperCase() || 'OTHER'];
        const text = [item.name, item.quality, item.subtitle, item.versionNote, item.fileSize, item.provider, provider, item.type]
            .filter(Boolean).join(' ').toLowerCase();
        return words.every(word => text.includes(word));
    }) : items;
    const { disk, p2p, online, other } = groupResources(matches);
    const magnet = p2p.filter(item => item.type.trim().toUpperCase() === 'MAGNET');
    const torrent = p2p.filter(item => item.type.trim().toUpperCase() === 'TORRENT');
    const tabs: Tab[] = [
        { key: 'disk', label: t('cloudDisk'), count: disk.length },
        { key: 'p2p', label: t('magnetTorrent'), count: p2p.length },
    ];
    if (online.length) tabs.push({ key: 'online', label: t('onlinePlay'), count: online.length });
    if (other.length) tabs.push({ key: 'other', label: t('resourceOtherCategory'), count: other.length });
    tabs.push({ key: 'comments', label: t('comments') });
    const selected = tabs.find(tab => tab.key === category) ?? tabs.find(tab => tab.count) ?? tabs[0];
    const type = p2pType || (magnet.length || !torrent.length ? 'magnet' : 'torrent');
    const render = (rows: ResourceLink[], empty?: string) => rows.length
        ? <div className={styles.list}>{rows.map(renderCard)}</div>
        : <p className={styles.empty}>{empty}</p>;
    const updateQuery = (value: string) => {
        setQuery(value);
        setCategory('');
        setP2pType('');
    };

    return (
        <>
            {(items.length > 3 || query) && (
                <div className={styles.find}>
                    <Input allowClear size="large" type="search" name="resourceFilter" autoComplete="off" prefix={<SearchOutlined aria-hidden />}
                        aria-label={t('library.filterWithin')} placeholder={t('library.findResource')}
                        value={query} onChange={event => updateQuery(event.target.value)} />
                    <span role="status">{words.length > 0 && t('library.resourceMatches', { count: matches.length })}</span>
                </div>
            )}
            <ResourceTabs label={t('downloadResources')} tabs={tabs} active={selected.key} select={key => {
                if (key === 'comments') setVisitedComments(true);
                setCategory(key);
            }}>
                {visitedComments && <div hidden={selected.key !== 'comments'}><CommentSection relateId={movieId} /></div>}
                {selected.key !== 'comments' && words.length > 0 && !matches.length ? (
                    <p className={styles.empty}>
                        {t('library.noResources')}
                        <button type="button" className="mx-2 py-3 font-medium text-[var(--accent)]" onClick={() => updateQuery('')}>
                            {t('library.clearFilter')}
                        </button>
                    </p>
                ) : (
                    <>
                        {selected.key === 'disk' && <DiskList items={disk} providers={providers} render={render} />}
                        {selected.key === 'p2p' && (
                            <ResourceTabs secondary label={t('magnetTorrent')} active={type} select={setP2pType} tabs={[
                                { key: 'magnet', label: t('magnet'), count: magnet.length },
                                { key: 'torrent', label: t('torrent'), count: torrent.length },
                            ]}>
                                {type === 'magnet' ? render(magnet, t('noMagnetResources')) : render(torrent, t('noTorrentResources'))}
                            </ResourceTabs>
                        )}
                        {selected.key === 'online' && render(online)}
                        {selected.key === 'other' && render(other)}
                    </>
                )}
            </ResourceTabs>
        </>
    );
}
