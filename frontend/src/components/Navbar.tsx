'use client';

import React, { Suspense, useCallback, useEffect, useRef, useState } from 'react';
import dynamic from 'next/dynamic';
import Link from 'next/link';
import Image from 'next/image';
import styles from './Navbar.module.css';
import { SITE_NAME } from '../lib/site';
import { App, Avatar, Badge, Dropdown, MenuProps } from 'antd';
import {
    BellOutlined, CloseCircleFilled, ControlOutlined, FireOutlined,
    SearchOutlined, LogoutOutlined, MenuOutlined, MoonOutlined, SunOutlined, TranslationOutlined,
    SwapOutlined, UserOutlined,
} from '@ant-design/icons';
import { usePathname, useRouter, useSearchParams } from 'next/navigation';
import { useTranslation } from 'react-i18next';
import { useTheme } from './ThemeProvider';
import { useAuthStore } from '../store/authStore';
import { api, isCurrentAuthToken } from '../lib/api';
import { accountLinks } from './accountLinks';
import SearchDestinations from './SearchDestinations';

const ADMIN_BACKUP_KEY = 'admin-auth-backup';

const NavbarMobileDrawer = dynamic(() => import('./NavbarMobileDrawer'), { ssr: false });
const NavbarSwitchAccountModal = dynamic(() => import('./NavbarSwitchAccountModal'), { ssr: false });

function NavbarDesktopSearch({
    onSearch,
    hotOpen,
    setHotOpen,
    loadHotSearches,
    hotSearchPanel,
}: {
    onSearch: (value: string) => void;
    hotOpen: boolean;
    setHotOpen: React.Dispatch<React.SetStateAction<boolean>>;
    loadHotSearches: () => Promise<void>;
    hotSearchPanel: React.ReactNode;
}) {
    const { t } = useTranslation();
    const searchParams = useSearchParams();
    const inAdmin = usePathname().startsWith('/admin');
    const keyword = searchParams.get('keyword') || '';
    const [draft, setDraft] = useState(keyword);
    const hotBoxRef = useRef<HTMLDivElement>(null);
    const inputRef = useRef<HTMLInputElement>(null);
    const trendingRef = useRef<HTMLButtonElement>(null);

    const clearSearch = () => {
        if (!inputRef.current) return;
        inputRef.current.value = '';
        setDraft('');
        if (keyword) {
            onSearch('');
        } else {
            // Clearing an unsubmitted draft should keep the current page and filters.
            inputRef.current.focus();
        }
    };

    useEffect(() => {
        const shortcut = (event: KeyboardEvent) => {
            if (event.key !== '/' || event.ctrlKey || event.altKey || event.metaKey || event.isComposing
                || window.location.pathname.startsWith('/admin') || document.querySelector('[role="dialog"]')
                || (event.target as Element)?.closest('input, textarea, select, [contenteditable]')) return;
            event.preventDefault();
            if (inputRef.current?.offsetWidth) {
                inputRef.current.focus();
                inputRef.current.select();
            } else {
                hotBoxRef.current?.parentElement?.querySelector<HTMLButtonElement>('[data-search-trigger]')?.click();
            }
        };
        document.addEventListener('keydown', shortcut);
        return () => document.removeEventListener('keydown', shortcut);
    }, []);

    useEffect(() => {
        if (!hotOpen) return;
        const onPointerDown = (event: MouseEvent) => {
            if (hotBoxRef.current && !hotBoxRef.current.contains(event.target as Node)) setHotOpen(false);
        };
        document.addEventListener('mousedown', onPointerDown);
        return () => document.removeEventListener('mousedown', onPointerDown);
    }, [hotOpen, setHotOpen]);

    return (
        <div ref={hotBoxRef} className={styles.search} onKeyDown={event => {
            if (event.key === 'Escape' && !event.nativeEvent.isComposing) {
                // Keep the browser from clearing the field independently of the URL.
                event.preventDefault();
                if (event.target instanceof Element && event.target.closest('[data-hot-keyword]')) {
                    trendingRef.current?.focus();
                }
                setHotOpen(false);
            }
        }} onBlur={event => {
            // A pointer click inside the popover may blur the input without focusing a button.
            if (event.relatedTarget && !event.currentTarget.contains(event.relatedTarget)) setHotOpen(false);
        }}>
            <form role="search" onSubmit={event => {
                event.preventDefault();
                onSearch(String(new FormData(event.currentTarget).get('keyword') || ''));
            }}>
                <button type="submit" aria-label={t('searchMovies')}><SearchOutlined aria-hidden /></button>
                <input ref={inputRef} key={keyword} type="search" name="keyword" autoComplete="off"
                    aria-label={t('searchMovies')} placeholder={t('searchMovies')} defaultValue={keyword}
                    enterKeyHint="search" aria-keyshortcuts={inAdmin ? undefined : '/'} onChange={event => setDraft(event.target.value)}
                    onFocus={event => { setDraft(event.currentTarget.value); setHotOpen(true); void loadHotSearches(); }} />
                <button type="button" className={styles.clear} data-applied={!!keyword}
                    aria-label={t('clearSearch')} onClick={clearSearch}>
                    <CloseCircleFilled aria-hidden />
                </button>
                <button ref={trendingRef} type="button" className={styles.trending} aria-label={t('recentHotSearches')}
                    title={t('recentHotSearches')} aria-expanded={hotOpen}
                    onClick={() => { setHotOpen(open => !open); void loadHotSearches(); }}>
                    <FireOutlined aria-hidden />
                </button>
            </form>
            {hotOpen && <div className={styles.popover}>
                <SearchDestinations keyword={draft} close={() => setHotOpen(false)} />
                {hotSearchPanel}
            </div>}
        </div>
    );
}

function CatalogLinks({ pathname }: { pathname: string }) {
    const params = useSearchParams();
    const { t } = useTranslation();
    const current = pathname !== '/' ? pathname : params.has('keyword') ? null
        : params.has('category') ? '/?category=' + params.get('category') : '/';
    return (
        <div className={styles.links} data-browse={pathname === '/' || pathname === '/hot'}>
            {[
                ['/', 'home'], ['/?category=mv', 'movies'], ['/?category=tv', 'tvShows'],
                ['/?category=ac', 'anime'], ['/hot', 'hot'],
                ['/resource-search', 'library.resources'], ['/ai-assistant', 'library.assistant'],
            ].map(([href, key]) => (
                <Link key={href} href={href} prefetch={false} aria-current={current === href ? 'page' : undefined}>
                    {t(key)}
                </Link>
            ))}
        </div>
    );
}

export default function Navbar() {
    const { user, token, login, logout } = useAuthStore();
    const { theme, toggleTheme } = useTheme();
    const { t, i18n } = useTranslation();
    const { message } = App.useApp();
    const router = useRouter();
    const pathname = usePathname();
    const inAdmin = pathname === '/admin' || pathname.startsWith('/admin/');
    const [searchDrawer, setSearchDrawer] = useState(false);
    const [drawerOpen, setDrawerOpen] = useState(false);
    const [unread, setUnread] = useState<{ token: string; count: number }>();
    const session = user ? token : null;
    const unreadCount = unread && unread.token === session ? unread.count : 0;
    const [mounted, setMounted] = useState(false);
    const [switchModalOpen, setSwitchModalOpen] = useState(false);
    const [hasAdminBackup, setHasAdminBackup] = useState(false);
    const [hotOpen, setHotOpen] = useState(false);
    const [hotKeywords, setHotKeywords] = useState<string[]>([]);
    const [hotStatus, setHotStatus] = useState<'idle' | 'loading' | 'ready' | 'failed'>('idle');
    const unreadRequest = useRef<AbortController | null>(null);

    const loadHotSearches = useCallback(async () => {
        if (hotStatus === 'ready' || hotStatus === 'loading') return;
        setHotStatus('loading');
        try {
            const res = await api('/api/movies/hot-searches?days=7&limit=8');
            if (!res.ok) throw new Error(`hot search request failed: ${res.status}`);
            const data = await res.json() as { keyword?: string }[];
            setHotKeywords((Array.isArray(data) ? data : [])
                .map((item) => String(item?.keyword || '').trim())
                .filter(Boolean));
            setHotStatus('ready');
        } catch {
            setHotStatus('failed');
        }
    }, [hotStatus]);

    const fetchUnreadCount = useCallback(async () => {
        unreadRequest.current?.abort();
        if (!session) {
            setUnread(undefined);
            return;
        }
        const controller = new AbortController();
        unreadRequest.current = controller;
        try {
            const res = await api('/api/notifications/unread-count', {
                signal: controller.signal,
                headers: { Authorization: `Bearer ${session}` },
            });
            if (!res.ok) return;
            const data = await res.json();
            if (!controller.signal.aborted && isCurrentAuthToken(session)) {
                setUnread({ token: session, count: Number(data.count || 0) });
            }
        } catch {
            if (!controller.signal.aborted) setUnread(undefined);
        }
    }, [session]);

    useEffect(() => {
        setMounted(true);
        try { setHasAdminBackup(Boolean(window.localStorage.getItem(ADMIN_BACKUP_KEY))); } catch { /* Storage unavailable. */ }
    }, []);

    useEffect(() => {
        fetchUnreadCount();
        window.addEventListener('notifications:refresh', fetchUnreadCount);
        return () => {
            unreadRequest.current?.abort();
            window.removeEventListener('notifications:refresh', fetchUnreadCount);
        };
    }, [fetchUnreadCount]);

    const handleLogout = () => {
        logout();
        setDrawerOpen(false);
        router.push('/');
    };

    const openSwitchModal = () => {
        setSwitchModalOpen(true);
    };

    const handleReturnAdmin = () => {
        const rawBackup = window.localStorage.getItem(ADMIN_BACKUP_KEY);
        if (!rawBackup) return;
        const backup = JSON.parse(rawBackup);
        login(backup.token, backup.user);
        window.localStorage.removeItem(ADMIN_BACKUP_KEY);
        setHasAdminBackup(false);
        setDrawerOpen(false);
        message.success(t('returnedToAdmin'));
        router.refresh();
    };

    const closeDrawer = () => {
        setDrawerOpen(false);
        setSearchDrawer(false);
    };

    const brand = (
        <Link href="/" className={styles.brand} aria-label={mounted ? t('siteName') : SITE_NAME} translate="no">
            <Image src="/yingwo.svg" alt="" width={32} height={32} unoptimized />
            <span>{mounted ? t('siteName') : SITE_NAME}</span>
        </Link>
    );

    if (!mounted) {
        return (
            <nav className={styles.bar}>
                <div className={styles.inner}>
                    <span className={styles.icon} aria-hidden><MenuOutlined /></span>
                    {brand}
                </div>
            </nav>
        );
    }

    const userMenuItems: MenuProps['items'] = [
        ...accountLinks(t, user?.role).map(({ href, label, icon }) => ({
            key: href,
            label: (
                <Link href={href} prefetch={false} onClick={closeDrawer} className="flex items-center gap-2">
                    <span>{label}</span>
                    {href === '/notifications' && <Badge count={unreadCount} size="small" />}
                </Link>
            ),
            icon,
        })),
        ...(hasAdminBackup ? [{
            key: 'returnAdmin',
            label: t('returnToAdmin'),
            icon: <SwapOutlined />,
            onClick: handleReturnAdmin,
        }] : []),
        ...(user?.role === 'ADMIN' ? [{
            key: 'switchAccount',
            label: t('switchAccount'),
            icon: <SwapOutlined />,
            onClick: openSwitchModal,
        }] : []),
        {
            key: 'logout',
            label: t('logout'),
            icon: <LogoutOutlined />,
            onClick: handleLogout,
        },
    ];

    const onSearch = (value: string) => {
        setHotOpen(false);
        const trimmed = value.trim();
        router.push(trimmed ? `/?keyword=${encodeURIComponent(trimmed)}` : '/');
    };

    const hotSearchPanel = (
        <div data-testid="hot-searches" className="w-full">
            <div className="mb-2 flex items-center gap-2 text-sm font-medium text-[var(--muted)]">
                <FireOutlined aria-hidden className="text-orange-500" />
                {t('recentHotSearches')}
            </div>
            {hotStatus === 'failed' ? (
                <div role="status" className="flex items-center justify-between gap-2 text-sm">
                    {t('library.searchFailed')}
                    <button type="button" className="min-h-11 px-2 !text-[var(--accent)]" onClick={loadHotSearches}>{t('retry')}</button>
                </div>
            ) : hotKeywords.length === 0 ? (
                <p className="mb-0 text-sm text-[var(--muted)]">
                    {hotStatus === 'ready' ? t('hotSearchEmpty') : t('loading')}
                </p>
            ) : (
                <div className={styles.hotTerms}>
                    {hotKeywords.map((term, index) => (
                        <button
                            key={term}
                            type="button"
                            data-hot-keyword={term}
                            onClick={() => { closeDrawer(); onSearch(term); }}
                            title={term}
                        >
                            <span>{index + 1}. </span><span>{term}</span>
                        </button>
                    ))}
                </div>
            )}
            <p className="mb-0 mt-2 text-xs text-[var(--muted)]">{t('hotSearchHint')}</p>
        </div>
    );

    return (
        <>
            <a className={styles.skip} href="#page-content">{t('skipToContent')}</a>
            <nav className={styles.bar} aria-label={t('menu')}>
                <div className={styles.inner}>
                    <button type="button" aria-label={t('menu')} title={t('menu')} data-testid="drawer-trigger"
                        aria-expanded={drawerOpen && !searchDrawer} aria-haspopup="dialog" className={`${styles.icon} ${styles.menuToggle}`} onClick={() => setDrawerOpen(true)}>
                        <MenuOutlined aria-hidden />
                    </button>
                    {brand}
                    {!inAdmin && <Suspense fallback={null}><CatalogLinks pathname={pathname} /></Suspense>}
                    <div className={styles.tools}>
                        <Suspense fallback={null}>
                            <NavbarDesktopSearch onSearch={onSearch} hotOpen={hotOpen} setHotOpen={setHotOpen}
                                loadHotSearches={loadHotSearches} hotSearchPanel={hotSearchPanel} />
                        </Suspense>
                        <button type="button" className={styles.phoneSearch} data-search-trigger aria-keyshortcuts={inAdmin ? undefined : '/'} aria-label={t('searchMovies')}
                            aria-haspopup="dialog" aria-expanded={drawerOpen && searchDrawer}
                            onClick={() => { setSearchDrawer(true); setDrawerOpen(true); void loadHotSearches(); }}>
                            <SearchOutlined aria-hidden />
                        </button>
                        <button type="button" className={styles.icon}
                            aria-label={theme === 'dark' ? t('switchLight') : t('switchDark')}
                            title={theme === 'dark' ? t('switchLight') : t('switchDark')} onClick={toggleTheme}>
                            {theme === 'dark' ? <SunOutlined aria-hidden /> : <MoonOutlined aria-hidden />}
                        </button>
                        <button type="button" className={styles.icon} aria-label={t('switchLanguage')} title={t('switchLanguage')}
                            onClick={() => i18n.changeLanguage(i18n.language === 'zh' ? 'en' : 'zh')}>
                            <TranslationOutlined aria-hidden />
                        </button>
                        {user?.role === 'ADMIN' && (
                            <Link href="/admin/automation" prefetch={false} aria-label={t('adminNav.title')}
                                title={t('adminNav.title')} data-testid="admin-console" className={styles.admin}>
                                <ControlOutlined aria-hidden />
                                <span className={styles.label}>{t('adminNav.title')}</span>
                            </Link>
                        )}
                        {user ? (
                            <>
                                <Link href="/notifications" aria-label={t('notifications')} className={styles.bell}>
                                    <Badge count={unreadCount} size="small"><BellOutlined aria-hidden /></Badge>
                                </Link>
                                <Dropdown menu={{ items: userMenuItems }} placement="bottomRight" trigger={['click']} arrow>
                                    <button type="button" className={styles.user} aria-label={t('myProfile')} aria-haspopup="menu">
                                        <Avatar size={30} icon={<UserOutlined />} />
                                        <span className={styles.nickname} translate="no">{user.nickname || user.username}</span>
                                    </button>
                                </Dropdown>
                            </>
                        ) : (
                            <>
                                <Link href="/login" className={styles.login}>{t('signIn')}</Link>
                                <Link href="/register" className={styles.register}>{t('signUp')}</Link>
                            </>
                        )}
                    </div>
                </div>
            </nav>

            {drawerOpen && (
                <NavbarMobileDrawer
                    open={drawerOpen}
                    focusSearch={searchDrawer}
                    onClose={closeDrawer}
                    onSearch={onSearch}
                    loadHotSearches={loadHotSearches}
                    showHot={hotStatus !== 'idle'}
                    hotSearchPanel={hotSearchPanel}
                    user={user}
                    unreadCount={unreadCount}
                    hasAdminBackup={hasAdminBackup}
                    onOpenSwitchModal={openSwitchModal}
                    onReturnAdmin={handleReturnAdmin}
                />
            )}

            {switchModalOpen && (
                <NavbarSwitchAccountModal
                    open={switchModalOpen}
                    onClose={() => setSwitchModalOpen(false)}
                    onSwitched={() => {
                        setHasAdminBackup(true);
                        setSwitchModalOpen(false);
                        setDrawerOpen(false);
                    }}
                />
            )}
        </>
    );
}
