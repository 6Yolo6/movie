'use client';

import React, { useEffect, useRef, useState } from 'react';
import Link from 'next/link';
import { App, ConfigProvider, Drawer, Spin } from 'antd';
import {
    AppstoreOutlined, AuditOutlined, BranchesOutlined, CloudDownloadOutlined, CloudSyncOutlined,
    CommentOutlined, DashboardOutlined, SearchOutlined, FlagOutlined, RobotOutlined, SettingOutlined, TeamOutlined, VideoCameraOutlined,
} from '@ant-design/icons';
import { usePathname, useRouter } from 'next/navigation';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '@/store/authStore';
import styles from './layout.module.css';

const sections = [
    { title: 'adminNav.operations', links: [
        { path: 'automation', label: 'qqAutomationMenu', Icon: BranchesOutlined },
        { path: 'resource-hub', label: 'adminNav.hub', Icon: CloudSyncOutlined },
        { path: 'gying-source', label: 'gyingSourceTitle', Icon: CloudDownloadOutlined },
        { path: 'monitoring', label: 'adminNav.monitoring', Icon: DashboardOutlined },
    ] },
    { title: 'adminNav.library', links: [
        { path: 'movies', label: 'movieMetadataManagement', Icon: VideoCameraOutlined },
        { path: 'audit', label: 'resourceManagement', Icon: AuditOutlined },
        { path: 'reports', label: 'resourceReports', Icon: FlagOutlined },
        { path: 'comments', label: 'commentManagement', Icon: CommentOutlined },
    ] },
    { title: 'adminNav.system', links: [
        { path: 'ai-models', label: 'adminNav.models', Icon: RobotOutlined },
        { path: 'users', label: 'userManagement', Icon: TeamOutlined },
        { path: 'settings', label: 'systemSettings', Icon: SettingOutlined },
    ] },
];

const tools: Record<string, Record<string, string>> = {
    automation: { center: 'automation.overview', settings: 'qqAutomationSettings', bot: 'qqAutomationBotLogs',
        channel: 'qqAutomationPostLogs', social: 'socialPublishingTab' },
    'resource-hub': { dashboard: 'resourceHubDashboard', duplicates: 'resourceHubDuplicates.tab',
        automation: 'resourceHubAutoSettings', manual: 'resourceHubManual', 'drive-workflows': 'cloudDriveWorkflows.title',
        tasks: 'resourceHubTasks', discoveries: 'resourceHubDiscoveries', 'missing-resources': 'resourceHubMissingResources' },
    'gying-source': { recent: 'gyingSourceRecentTab', catalog: 'gyingSourceCatalogTab', metadata: 'gyingSourceMetadataTab',
        trailers: 'gyingSourceTrailerTab', health: 'gyingSourceHealthTab', account: 'gyingSourceAccountTab' },
};

function AdminNavigation() {
    const pathname = usePathname();
    const { t } = useTranslation();
    const [open, setOpen] = useState(false);
    const [query, setQuery] = useState('');
    const search = useRef<HTMLInputElement>(null);
    const drawerSearch = useRef<HTMLInputElement>(null);
    const focusSearch = useRef(false);
    const normalized = query.trim().toLowerCase();
    const close = () => { setOpen(false); setQuery(''); };
    useEffect(() => {
        const find = (event: KeyboardEvent) => {
            if (event.defaultPrevented || event.key !== '/' || event.ctrlKey || event.metaKey || event.altKey || event.isComposing ||
                document.querySelector('[role="dialog"]:focus-within') ||
                (event.target as Element)?.closest('input, textarea, select, [contenteditable]')) return;
            event.preventDefault();
            if (search.current?.offsetWidth) {
                search.current.focus();
                search.current.select();
            } else {
                focusSearch.current = true;
                setOpen(true);
            }
        };
        document.addEventListener('keydown', find);
        return () => document.removeEventListener('keydown', find);
    }, []);
    const all = sections.flatMap(section => section.links);
    const current = all.find(link => pathname === '/admin/' + link.path);
    const related = sections.find(section => current && section.links.includes(current))?.links ?? all;
    const shortcuts = related.slice(0, 2);
    if (current && !shortcuts.includes(current)) shortcuts[1] = current;
    const linkTo = ({ path, label, Icon }: typeof all[number]) => (
        <Link key={path} href={'/admin/' + path} prefetch={false} className={styles.link}
            aria-current={current?.path === path ? 'page' : undefined} onClick={close}>
            <Icon aria-hidden />
            <span>{t(label)}</span>
        </Link>
    );
    const matches = all.flatMap(link => {
        const label = t(link.label);
        const pages = [{ id: '', name: label }, ...Object.entries(tools[link.path] ?? {}).map(([id, key]) => ({ id, name: t(key) }))];
        return pages.filter(page => [page.name, link.path, page.id].join(' ').toLowerCase().includes(normalized))
            .map(page => ({ ...page, path: link.path, label }));
    });
    const navigate = (event: React.KeyboardEvent<HTMLElement>) => {
        if (event.nativeEvent.isComposing || event.ctrlKey || event.metaKey || event.altKey) return;
        const input = event.currentTarget.querySelector('input');
        if (event.key === 'Escape' && query) {
            event.preventDefault();
            event.stopPropagation();
            setQuery('');
            input?.focus();
        }
        if (event.key === 'Enter' && normalized && event.target === input) {
            event.preventDefault();
            event.currentTarget.querySelector('a')?.click();
        }
        if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return;
        event.preventDefault();
        const entries = Array.from(event.currentTarget.querySelectorAll<HTMLElement>('input, a'));
        const currentIndex = entries.indexOf(event.target as HTMLElement);
        const step = event.key === 'ArrowDown' ? 1 : -1;
        entries[(currentIndex + step + entries.length) % entries.length]?.focus();
    };
    const menu = (mobile: boolean) => (
        <nav aria-label={t('adminNav.title')} className={styles.menu} onKeyDown={navigate}>
            <label className={styles.find}>
                <SearchOutlined aria-hidden />
                <input type="search" placeholder={t('filmTools.search')} aria-label={t('filmTools.search')}
                    ref={mobile ? drawerSearch : search} aria-keyshortcuts="/" enterKeyHint="go"
                    value={query} onChange={event => setQuery(event.target.value)} />
                {!mobile && !query && <kbd>/</kbd>}
            </label>
            {normalized ? <div>
                {!matches.length && <p role="status">{t('filmTools.noMatch')}</p>}
                {matches.map(({ id, name, path, label }) => (
                    <a key={path + id} href={'/admin/' + path + (id ? '?tab=' + id : '')}
                        className={styles.result} onClick={close}>
                        {id && <small>{label}</small>}{name}
                    </a>
                ))}
            </div> : sections.map(({ title, links }) => (
                <div key={title}>
                    <h2>{t(title)}</h2>
                    {links.map(linkTo)}
                </div>
            ))}
        </nav>
    );
    return (
        <>
            <a className={styles.skip} href="#admin-workspace">{t('skipToContent')}</a>
            <aside className={styles.rail}>{menu(false)}</aside>
            <nav className={styles.shortcuts} aria-label={t('adminNav.shortcuts')}>
                <button type="button" className={styles.link} onClick={() => setOpen(true)}
                    aria-haspopup="dialog" aria-expanded={open}>
                    <AppstoreOutlined aria-hidden />
                    <span>{t('adminNav.all')}</span>
                </button>
                <div className={styles.segment}>{shortcuts.map(linkTo)}</div>
            </nav>
            <Drawer title={t('adminNav.title')} placement="left" open={open} onClose={close} afterOpenChange={visible => { if (visible && focusSearch.current) drawerSearch.current?.focus(); focusSearch.current = false; }}
                styles={{ wrapper: { width: 'min(320px, 92vw)' }, body: { padding: 16, overscrollBehavior: 'contain' } }}>
                {menu(true)}
            </Drawer>
        </>
    );
}

export default function AdminLayout({ children }: { children: React.ReactNode }) {
    const pathname = usePathname();
    const user = useAuthStore((state) => state.user);
    const router = useRouter();
    const { message } = App.useApp();
    const { i18n } = useTranslation();
    const [hydrated, setHydrated] = useState(false);
    const redirectedRef = useRef(false);

    useEffect(() => {
        if (useAuthStore.persist.hasHydrated()) {
            queueMicrotask(() => setHydrated(true));
            return;
        }
        return useAuthStore.persist.onFinishHydration(() => {
            setHydrated(true);
        });
    }, []);

    const isAdmin = hydrated && user?.role === 'ADMIN';

    useEffect(() => {
        if (!hydrated || isAdmin || redirectedRef.current) return;
        redirectedRef.current = true;
        message.error(i18n.t('adminAccessRequired'));
        router.replace('/');
    }, [hydrated, i18n, isAdmin, message, router]);

    if (!hydrated || !isAdmin) {
        return (
            <div className="flex min-h-[60vh] items-center justify-center">
                <Spin size="large" />
            </div>
        );
    }

    return (
        <div className={styles.shell}>
            <AdminNavigation />
            <ConfigProvider theme={{
                token: { fontSize: 14, controlHeight: 38, controlHeightSM: 32, borderRadius: 9, borderRadiusLG: 16 },
                components: {
                    Button: { fontWeight: 550, primaryShadow: 'none', defaultShadow: 'none', dangerShadow: 'none' },
                    Table: { cellPaddingBlock: 13, cellPaddingInline: 14, headerBorderRadius: 12 },
                    Card: { headerFontSize: 17, bodyPadding: 22 },
                },
            }}>
                <main id="admin-workspace" tabIndex={-1} key={user?.id}
                    className={styles.workspace} data-admin-page={pathname.split('/').at(-1)}>
                    {children}
                </main>
            </ConfigProvider>
        </div>
    );
}
