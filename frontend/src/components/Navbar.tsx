'use client';

import React, { Suspense, useCallback, useEffect, useRef, useState } from 'react';
import dynamic from 'next/dynamic';
import Link from 'next/link';
import { SITE_NAME } from '../lib/site';
import { App, Avatar, Badge, Button, Dropdown, Input, MenuProps, Space, Switch, Tooltip } from 'antd';
import {
    BellOutlined, CloudDownloadOutlined, CloudSyncOutlined, CloudUploadOutlined, CommentOutlined, DatabaseOutlined, ExclamationCircleOutlined, FireOutlined, HeartOutlined,
    LoginOutlined, LogoutOutlined, MenuOutlined, MoonOutlined, SunOutlined, TranslationOutlined,
    NotificationOutlined, SwapOutlined, UserOutlined,
} from '@ant-design/icons';
import { useRouter, useSearchParams } from 'next/navigation';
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

    useEffect(() => {
        if (!hotOpen) return;
        const onPointerDown = (event: MouseEvent) => {
            if (hotBoxRef.current && !hotBoxRef.current.contains(event.target as Node)) setHotOpen(false);
        };
        document.addEventListener('mousedown', onPointerDown);
        return () => document.removeEventListener('mousedown', onPointerDown);
    }, [hotOpen, setHotOpen]);

    return (
        <div ref={hotBoxRef} className="relative hidden md:block">
            <div className="flex items-center">
                <Input.Search
                    key={keyword}
                    placeholder={t('searchMovies')}
                    defaultValue={keyword}
                    onSearch={onSearch}
                    onFocus={() => { setHotOpen(true); void loadHotSearches(); }}
                    style={{ width: 250 }}
                    allowClear
                />
                <Tooltip title={t('recentHotSearches')}>
                    <Button
                        type="text"
                        size="small"
                        aria-label={t('recentHotSearches')}
                        onClick={() => { setHotOpen((open) => !open); void loadHotSearches(); }}
                        icon={<FireOutlined className="text-orange-500" />}
                    />
                </Tooltip>
            </div>
            {hotOpen && (
                <div className="absolute right-0 top-full z-50 mt-2 rounded-xl border border-gray-200 bg-white p-3 shadow-lg dark:border-zinc-700 dark:bg-[#1f1f1f]">
                    {hotSearchPanel}
                </div>
            )}
        </div>
    );
}

export default function Navbar() {
    const { user, token, login, logout } = useAuthStore();
    const { theme, toggleTheme } = useTheme();
    const { t, i18n } = useTranslation();
    const { message } = App.useApp();
    const router = useRouter();
    const [drawerOpen, setDrawerOpen] = useState(false);
    const [unreadCount, setUnreadCount] = useState(0);
    const [mounted, setMounted] = useState(false);
    const [switchModalOpen, setSwitchModalOpen] = useState(false);
    const [hasAdminBackup, setHasAdminBackup] = useState(false);
    const [hotOpen, setHotOpen] = useState(false);
    const [hotKeywords, setHotKeywords] = useState<string[]>([]);
    const [hotLoaded, setHotLoaded] = useState(false);

    const loadHotSearches = useCallback(async () => {
        if (hotLoaded) return;
        setHotLoaded(true);
        try {
            const res = await api('/api/movies/hot-searches?days=7&limit=8');
            if (!res.ok) throw new Error(`hot search request failed: ${res.status}`);
            const data = await res.json() as { keyword?: string }[];
            setHotKeywords((Array.isArray(data) ? data : [])
                .map((item) => String(item?.keyword || '').trim())
                .filter(Boolean));
        } catch {
            setHotKeywords([]);
        }
    }, [hotLoaded]);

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
        setHasAdminBackup(Boolean(window.localStorage.getItem(ADMIN_BACKUP_KEY)));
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

    const closeDrawer = () => setDrawerOpen(false);

    if (!mounted) {
        return (
            <nav className="flex items-center justify-between px-4 sm:px-6 py-3 bg-white/90 text-gray-900 border-b border-gray-200 dark:bg-[#141414]/90 dark:text-white dark:border-[#1f1f1f] sticky top-0 z-50 backdrop-blur-md">
                <div className="flex items-center gap-4 sm:gap-8">
                    <Button type="text" icon={<MenuOutlined />} aria-label={t('menu')} className="!text-lg !text-gray-400" disabled />
                    <Link href="/" className="flex shrink-0 items-baseline gap-1.5 whitespace-nowrap">
                        <span className="text-xl sm:text-2xl font-bold text-transparent bg-clip-text bg-gradient-to-r from-blue-500 to-teal-400">{SITE_NAME}</span>
                    </Link>
                </div>
                <div className="h-8 w-28 rounded bg-gray-100 dark:bg-white/10" />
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
            label: <Link href="/invitations" onClick={closeDrawer}>邀请注册</Link>,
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
        ...(user?.role === 'ADMIN' ? [
            {
                key: 'settings',
                label: <Link href="/admin/settings" onClick={closeDrawer}>{t('systemSettings')}</Link>,
                icon: <UserOutlined />,
            },
            {
                key: 'users',
                label: <Link href="/admin/users" onClick={closeDrawer}>{t('userManagement')}</Link>,
                icon: <UserOutlined />,
            },
            {
                key: 'resources',
                label: <Link href="/admin/audit" onClick={closeDrawer}>{t('resourceManagement')}</Link>,
                icon: <CloudUploadOutlined />,
            },
            {
                key: 'movies',
                label: <Link href="/admin/movies" onClick={closeDrawer}>{t('movieMetadataManagement')}</Link>,
                icon: <DatabaseOutlined />,
            },
            {
                key: 'reports',
                label: <Link href="/admin/reports" onClick={closeDrawer}>{t('resourceReports')}</Link>,
                icon: <ExclamationCircleOutlined />,
            },
            {
                key: 'resourceHub',
                label: <Link href="/admin/resource-hub" onClick={closeDrawer}>{t('resourceHubTitle')}</Link>,
                icon: <CloudSyncOutlined />,
            },
            {
                key: 'aiModels',
                label: <Link href="/admin/ai-models" onClick={closeDrawer}>AI 模型配置</Link>,
                icon: <DatabaseOutlined />,
            },
            {
                key: 'gyingSource',
                label: <Link href="/admin/gying-source" onClick={closeDrawer}>{t('gyingSourceTitle')}</Link>,
                icon: <CloudDownloadOutlined />,
            },
            {
                key: 'automation',
                label: <Link href="/admin/automation" onClick={closeDrawer}>{t('qqAutomationMenu')}</Link>,
                icon: <NotificationOutlined />,
            },
            {
                key: 'monitoring',
                label: <Link href="/admin/monitoring" onClick={closeDrawer}>后台监控</Link>,
                icon: <DatabaseOutlined />,
            },
            {
                key: 'comments',
                label: <Link href="/admin/comments" onClick={closeDrawer}>{t('commentManagement')}</Link>,
                icon: <CommentOutlined />,
            },
        ] : []),
        {
            key: 'logout',
            label: t('logout'),
            icon: <LogoutOutlined />,
            onClick: handleLogout,
        },
    ];

    const onSearch = (value: string) => {
        const trimmed = value.trim();
        router.push(trimmed ? `/?keyword=${encodeURIComponent(trimmed)}` : '/');
    };

    const hotSearchPanel = (
        <div data-testid="hot-searches" className="w-64">
            <div className="mb-2 flex items-center gap-2 text-xs font-medium text-gray-500 dark:text-gray-400">
                <FireOutlined className="text-orange-500" />
                {t('recentHotSearches')}
            </div>
            {hotKeywords.length === 0 ? (
                <p className="mb-0 text-xs text-gray-400 dark:text-gray-500">
                    {hotLoaded ? t('hotSearchEmpty') : t('loading')}
                </p>
            ) : (
                <div className="flex flex-wrap gap-2">
                    {hotKeywords.map((term, index) => (
                        <button
                            key={term}
                            type="button"
                            data-hot-keyword={term}
                            onClick={() => { setHotOpen(false); onSearch(term); }}
                            className="max-w-full cursor-pointer truncate rounded-full border border-gray-200 px-3 py-1 text-xs text-gray-600 transition-colors hover:border-orange-300 hover:text-orange-500 dark:border-zinc-700 dark:text-gray-300"
                            title={term}
                        >
                            {index + 1}. {term}
                        </button>
                    ))}
                </div>
            )}
            <p className="mb-0 mt-2 text-[11px] text-gray-400 dark:text-gray-500">{t('hotSearchHint')}</p>
        </div>
    );

    return (
        <>
            <nav className="flex items-center justify-between px-4 sm:px-6 py-3 bg-white/90 text-gray-900 border-b border-gray-200 dark:bg-[#141414]/90 dark:text-white dark:border-[#1f1f1f] sticky top-0 z-50 backdrop-blur-md">
                <div className="flex items-center gap-4 sm:gap-8">
                    {/* Hamburger for mobile */}
                    <Tooltip title={t('menu')}>
                        <Button
                            type="text"
                            icon={<MenuOutlined />}
                            aria-label={t('menu')}
                            data-testid="drawer-trigger"
                            className="!text-lg !text-gray-700 dark:!text-gray-200"
                            onClick={() => setDrawerOpen(true)}
                        />
                    </Tooltip>
                    <Link href="/" className="flex shrink-0 items-baseline gap-1.5 whitespace-nowrap">
                        <span className="text-xl sm:text-2xl font-bold text-transparent bg-clip-text bg-gradient-to-r from-blue-500 to-teal-400">{t('siteName')}</span>
                    </Link>
                    {/* Desktop nav links */}
                    <div className="hidden xl:flex gap-5 2xl:gap-6 text-gray-600 dark:text-gray-400 font-medium whitespace-nowrap">
                        <Link href="/" className="hover:text-blue-600 dark:hover:text-white transition-colors">{t('home')}</Link>
                        <Link href="/?category=mv" className="hover:text-blue-600 dark:hover:text-white transition-colors">{t('movies')}</Link>
                        <Link href="/?category=tv" className="hover:text-blue-600 dark:hover:text-white transition-colors">{t('tvShows')}</Link>
                        <Link href="/?category=ac" className="hover:text-blue-600 dark:hover:text-white transition-colors">{t('anime')}</Link>
                        <Link href="/hot" className="hover:text-orange-500 dark:hover:text-orange-400 transition-colors inline-flex items-center gap-1">
                            <FireOutlined /> {t('hot')}
                        </Link>
                    </div>
                </div>

                <div className="flex items-center gap-3 sm:gap-6">
                    {/* Desktop search with recent hot searches */}
                    <Suspense fallback={null}>
                        <NavbarDesktopSearch
                            onSearch={onSearch}
                            hotOpen={hotOpen}
                            setHotOpen={setHotOpen}
                            loadHotSearches={loadHotSearches}
                            hotSearchPanel={hotSearchPanel}
                        />
                    </Suspense>

                    {/* Theme toggle: keep a compact, visible control on phones. */}
                    <span className="hidden sm:inline-flex">
                        <Switch
                            checkedChildren={t('darkMode')}
                            unCheckedChildren={t('lightMode')}
                            checked={theme === 'dark'}
                            onChange={toggleTheme}
                            size="small"
                        />
                    </span>
                    <Button
                        type="text"
                        className="sm:!hidden !px-1"
                        aria-label={theme === 'dark' ? t('lightMode') : t('darkMode')}
                        title={theme === 'dark' ? t('lightMode') : t('darkMode')}
                        icon={theme === 'dark' ? <SunOutlined /> : <MoonOutlined />}
                        onClick={toggleTheme}
                    />

                    {/* Language toggle: keep a compact, visible control on phones. */}
                    <span className="hidden sm:inline-flex">
                        <Switch
                            checkedChildren="中"
                            unCheckedChildren="En"
                            checked={i18n.language === 'zh'}
                            onChange={(checked) => i18n.changeLanguage(checked ? 'zh' : 'en')}
                            size="small"
                        />
                    </span>
                    <Button
                        type="text"
                        className="sm:!hidden !px-1"
                        aria-label={t('language')}
                        title={t('language')}
                        icon={<TranslationOutlined />}
                        onClick={() => i18n.changeLanguage(i18n.language === 'zh' ? 'en' : 'zh')}
                    />

                    {/* User area */}
                    {user ? (
                        <Space size={8}>
                            <Link href="/notifications" aria-label={t('notifications')} className="hidden sm:inline-block">
                                <Badge count={unreadCount} size="small">
                                    <Button type="text" shape="circle" icon={<BellOutlined />} />
                                </Badge>
                            </Link>
                            <Dropdown menu={{ items: userMenuItems }} placement="bottomRight" arrow>
                                <Space className="cursor-pointer hover:bg-gray-100 dark:hover:bg-white/10 p-1.5 sm:p-2 rounded-lg transition-colors">
                                    <Avatar size={28} icon={<UserOutlined />} className="bg-gradient-to-r from-blue-600 to-teal-500" />
                                    <span className="text-gray-700 dark:text-gray-300 font-medium hidden sm:block">{user.nickname || user.username}</span>
                                </Space>
                            </Dropdown>
                        </Space>
                    ) : (
                        <Space size={4}>
                            <Link href="/login">
                                <Button type="text" size="small">{t('signIn')}</Button>
                            </Link>
                            <Link href="/register" className="hidden lg:inline">
                                <Button type="primary" icon={<LoginOutlined />} size="small" className="bg-blue-600">{t('signUp')}</Button>
                            </Link>
                        </Space>
                    )}
                </div>
            </nav>

            {drawerOpen && (
                <NavbarMobileDrawer
                    open={drawerOpen}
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
