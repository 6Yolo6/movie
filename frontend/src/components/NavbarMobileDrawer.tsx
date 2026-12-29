'use client';

import React from 'react';
import Link from 'next/link';
import { Badge, Drawer, Input } from 'antd';
import {
    BellOutlined,
    CloudDownloadOutlined,
    CloudUploadOutlined,
    ControlOutlined,
    DesktopOutlined,
    FireOutlined,
    HeartOutlined,
    HomeOutlined,
    PlaySquareOutlined,
    RobotOutlined,
    SwapOutlined,
    UserOutlined,
    VideoCameraOutlined,
} from '@ant-design/icons';
import { useSearchParams } from 'next/navigation';
import { useTranslation } from 'react-i18next';

interface DrawerUser {
    role: string;
}

interface NavbarMobileDrawerProps {
    open: boolean;
    onClose: () => void;
    onSearch: (value: string) => void;
    loadHotSearches: () => Promise<void>;
    hotKeywords: string[];
    hotSearchPanel: React.ReactNode;
    user: DrawerUser | null;
    unreadCount: number;
    hasAdminBackup: boolean;
    onOpenSwitchModal: () => void;
    onReturnAdmin: () => void;
}

function DrawerSearchInput({
    onSearch,
    onClose,
    loadHotSearches,
}: {
    onSearch: (value: string) => void;
    onClose: () => void;
    loadHotSearches: () => Promise<void>;
}) {
    const { t } = useTranslation();
    const searchParams = useSearchParams();
    const keyword = searchParams.get('keyword') || '';

    return (
        <Input.Search
            key={keyword}
            placeholder={t('searchMovies')}
            defaultValue={keyword}
            onSearch={(value) => {
                onSearch(value);
                onClose();
            }}
            onFocus={() => void loadHotSearches()}
            allowClear
        />
    );
}

export default function NavbarMobileDrawer({
    open,
    onClose,
    onSearch,
    loadHotSearches,
    hotKeywords,
    hotSearchPanel,
    user,
    unreadCount,
    hasAdminBackup,
    onOpenSwitchModal,
    onReturnAdmin,
}: NavbarMobileDrawerProps) {
    const { t } = useTranslation();

    const navLinks = [
        ...(user?.role === 'ADMIN' ? [{ href: '/admin/automation', label: t('adminNav.title'), icon: <ControlOutlined /> }] : []),
        { href: '/', label: t('home'), icon: <HomeOutlined /> },
        { href: '/?category=mv', label: t('movies'), icon: <PlaySquareOutlined /> },
        { href: '/?category=tv', label: t('tvShows'), icon: <DesktopOutlined /> },
        { href: '/?category=ac', label: t('anime'), icon: <VideoCameraOutlined /> },
        { href: '/hot', label: t('hot'), icon: <FireOutlined /> },
        { href: '/resource-search', label: t('navSearchResources'), icon: <CloudDownloadOutlined /> },
        { href: '/ai-assistant', label: t('navAiAssistant'), icon: <RobotOutlined /> },
    ];

    return (
        <Drawer
            title={
                <div className="flex items-center gap-2">
                    <span className="text-xl font-bold text-transparent bg-clip-text bg-gradient-to-r from-blue-500 to-teal-400">{t('siteName')}</span>
                </div>
            }
            placement="left"
            open={open}
            onClose={onClose}
            styles={{ wrapper: { width: 280 }, body: { padding: '8px 0' } }}
        >
            <div className="px-4 mb-4">
                <React.Suspense fallback={null}>
                    <DrawerSearchInput
                        onSearch={onSearch}
                        onClose={onClose}
                        loadHotSearches={loadHotSearches}
                    />
                </React.Suspense>
                {hotKeywords.length > 0 && (
                    <div className="mt-3">{hotSearchPanel}</div>
                )}
            </div>

            <div className="flex flex-col">
                {navLinks.map(link => (
                    <Link
                        key={link.href}
                        href={link.href}
                        onClick={onClose}
                        className="flex items-center gap-3 px-6 py-3 text-gray-700 dark:text-gray-300 hover:bg-blue-50 dark:hover:bg-blue-900/20 hover:text-blue-600 transition-colors text-base"
                    >
                        {link.icon}
                        <span>{link.label}</span>
                    </Link>
                ))}
            </div>

            {user && (
                <>
                    <div className="border-t border-gray-200 dark:border-gray-700 my-2" />
                    <Link
                        href="/notifications"
                        onClick={onClose}
                        className="flex items-center gap-3 px-6 py-3 text-blue-500 hover:bg-blue-50 dark:hover:bg-blue-900/20 transition-colors text-base"
                    >
                        <BellOutlined />
                        <span>{t('notifications')}</span>
                        <Badge count={unreadCount} size="small" />
                    </Link>
                    <Link
                        href="/devices"
                        onClick={onClose}
                        className="flex items-center gap-3 px-6 py-3 text-gray-700 dark:text-gray-300 hover:bg-blue-50 dark:hover:bg-blue-900/20 hover:text-blue-600 transition-colors text-base"
                    >
                        <UserOutlined />
                        <span>{t('loginDevices')}</span>
                    </Link>
                    <Link
                        href="/favorites"
                        onClick={onClose}
                        className="flex items-center gap-3 px-6 py-3 text-red-500 hover:bg-red-50 dark:hover:bg-red-900/20 transition-colors text-base"
                    >
                        <HeartOutlined />
                        <span>{t('myFavorites')}</span>
                    </Link>
                    {(user.role === 'ADMIN' || user.role === 'PUBLISHER') && (
                        <Link
                            href="/my-resources"
                            onClick={onClose}
                            className="flex items-center gap-3 px-6 py-3 text-blue-500 hover:bg-blue-50 dark:hover:bg-blue-900/20 transition-colors text-base"
                        >
                            <CloudUploadOutlined />
                            <span>{t('myResources')}</span>
                        </Link>
                    )}
                    {user.role === 'ADMIN' && (
                        <button
                            type="button"
                            onClick={onOpenSwitchModal}
                            className="flex items-center gap-3 px-6 py-3 text-gray-700 dark:text-gray-300 hover:bg-blue-50 dark:hover:bg-blue-900/20 hover:text-blue-600 transition-colors text-base text-left w-full"
                        >
                            <SwapOutlined />
                            <span>{t('switchAccount')}</span>
                        </button>
                    )}
                    {hasAdminBackup && (
                        <button
                            type="button"
                            onClick={onReturnAdmin}
                            className="flex items-center gap-3 px-6 py-3 text-gray-700 dark:text-gray-300 hover:bg-blue-50 dark:hover:bg-blue-900/20 hover:text-blue-600 transition-colors text-base text-left w-full"
                        >
                            <SwapOutlined />
                            <span>{t('returnToAdmin')}</span>
                        </button>
                    )}
                </>
            )}
        </Drawer>
    );
}
