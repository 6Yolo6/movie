'use client';

import React, { Suspense, useCallback, useEffect, useRef, useState } from 'react';
import dynamic from 'next/dynamic';
import Link from 'next/link';
import Image from 'next/image';
import styles from './Navbar.module.css';
import { SITE_NAME } from '../lib/site';
import { App, Avatar, Badge, Dropdown, MenuProps } from 'antd';
import {
    BellOutlined, CloseCircleFilled, CloudUploadOutlined, ControlOutlined, FireOutlined, HeartOutlined,
    SearchOutlined, LogoutOutlined, MenuOutlined, MoonOutlined, SunOutlined, TranslationOutlined,
    SwapOutlined, UserOutlined,
} from '@ant-design/icons';
import { usePathname, useRouter, useSearchParams } from 'next/navigation';
import { useTranslation } from 'react-i18next';
import { useTheme } from './ThemeProvider';
import { useAuthStore } from '../store/authStore';
import { api } from '../lib/api';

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
    const keyword = searchParams.get('keyword') || '';
    const hotBoxRef = useRef<HTMLDivElement>(null);
    const inputRef = useRef<HTMLInputElement>(null);
    const trendingRef = useRef<HTMLButtonElement>(null);

    const clearSearch = () => {
        if (!inputRef.current) return;
        inputRef.current.value = '';
        if (keyword) {
            onSearch('');
        } else {
            // Clearing an unsubmitted draft should keep the current page and filters.
            inputRef.current.focus();
        }
    };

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
                    onFocus={() => { setHotOpen(true); void loadHotSearches(); }} />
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
            {hotOpen && <div className={styles.popover}>{hotSearchPanel}</div>}
        </div>
    );
}

function CatalogLinks({ pathname }: { pathname: string }) {
    const params = useSearchParams();
    const { t } = useTranslation();
    const current = pathname === '/hot' ? '/hot' : pathname !== '/' || params.has('keyword') ? null
        : params.has('category') ? '/?category=' + params.get('category') : '/';
    return (
        <div className={styles.links}>
            {[
                ['/', 'home'], ['/?category=mv', 'movies'], ['/?category=tv', 'tvShows'],
                ['/?category=ac', 'anime'], ['/hot', 'hot'],
            ].map(([href, key]) => (
                <Link key={href} href={href} aria-current={current === href ? 'page' : undefined}>{t(key)}</Link>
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
    const [unreadCount, setUnreadCount] = useState(0);
    const [mounted, setMounted] = useState(false);
    const [switchModalOpen, setSwitchModalOpen] = useState(false);
    const [hasAdminBackup, setHasAdminBackup] = useState(false);
    const [hotOpen, setHotOpen] = useState(false);
    const [hotKeywords, setHotKeywords] = useState<string[]>([]);
    const [hotStatus, setHotStatus] = useState<'idle' | 'loading' | 'ready'>('idle');

    const loadHotSearches = useCallback(async () => {
        if (hotStatus !== 'idle') return;
        setHotStatus('loading');
        try {
            const res = await api('/api/movies/hot-searches?days=7&limit=8');
            if (!res.ok) throw new Error(`hot search request failed: ${res.status}`);
            const data = await res.json() as { keyword?: string }[];
            setHotKeywords((Array.isArray(data) ? data : [])
                .map((item) => String(item?.keyword || '').trim())
                .filter(Boolean));
        } catch {
            setHotKeywords([]);
        } finally {
            setHotStatus('ready');
        }
    }, [hotStatus]);

    const fetchUnreadCount = useCallback(async () => {
        if (!user || !token) {
            setUnreadCount(0);
            return;
        }
        try {
            const res = await api('/api/notifications/unread-count', {
                headers: { Authorization: `Bearer ${token}` },
            });
            if (res.ok) {
                const data = await res.json();
                setUnreadCount(Number(data.count || 0));
            }
        } catch {
            setUnreadCount(0);
        }
    }, [token, user]);

    useEffect(() => {
        setMounted(true);
        try { setHasAdminBackup(Boolean(window.localStorage.getItem(ADMIN_BACKUP_KEY))); } catch { /* Storage unavailable. */ }
    }, []);

    useEffect(() => {
        fetchUnreadCount();
        window.addEventListener('notifications:refresh', fetchUnreadCount);
        return () => window.removeEventListener('notifications:refresh', fetchUnreadCount);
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
        {
            key: 'profile',
            label: <Link href="/profile" onClick={closeDrawer}>{t('myProfile')}</Link>,
            icon: <UserOutlined />,
        },
        {
            key: 'devices',
            label: <Link href="/devices" onClick={closeDrawer}>{t('loginDevices')}</Link>,
            icon: <UserOutlined />,
        },
        {
            key: 'notifications',
            label: (
                <Link href="/notifications" onClick={closeDrawer} className="flex items-center gap-2">
                    <span>{t('notifications')}</span>
                    <Badge count={unreadCount} size="small" />
                </Link>
            ),
            icon: <BellOutlined />,
        },
        {
            key: 'favorites',
            label: <Link href="/favorites" onClick={closeDrawer}>{t('myFavorites')}</Link>,
            icon: <HeartOutlined />,
        },
        ...((user?.role === 'ADMIN' || user?.role === 'PUBLISHER') ? [{
            key: 'myResources',
            label: <Link href="/my-resources" onClick={closeDrawer}>{t('myResources')}</Link>,
            icon: <CloudUploadOutlined />,
        }] : []),
        {
            key: 'invitations',
            label: <Link href="/invitations" onClick={closeDrawer}>{t('invitationTitle')}</Link>,
            icon: <UserOutlined />,
        },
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
            {hotKeywords.length === 0 ? (
                <p className="mb-0 text-sm text-[var(--muted)]">
                    {hotStatus === 'ready' ? t('hotSearchEmpty') : t('loading')}
                </p>
            ) : (
                <div className="flex flex-wrap gap-2">
                    {hotKeywords.map((term, index) => (
                        <button
                            key={term}
                            type="button"
                            data-hot-keyword={term}
                            onClick={() => { closeDrawer(); onSearch(term); }}
                            className="min-h-10 max-w-full truncate rounded-full bg-[var(--soft)] px-3 py-1 text-sm text-foreground hover:text-[var(--accent)]"
                            title={term}
                        >
                            {index + 1}. {term}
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
                        <button type="button" className={styles.phoneSearch} aria-label={t('searchMovies')}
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
                    hotKeywords={hotKeywords}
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
