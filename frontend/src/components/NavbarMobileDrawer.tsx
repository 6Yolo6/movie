'use client';

import React from 'react';
import Link from 'next/link';
import Image from 'next/image';
import styles from './Navbar.module.css';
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
    MailOutlined,
    UserAddOutlined,
    VideoCameraOutlined,
} from '@ant-design/icons';
import { usePathname, useSearchParams } from 'next/navigation';
import { useTranslation } from 'react-i18next';

interface DrawerUser {
    role: string;
}

interface NavbarMobileDrawerProps {
    open: boolean;
    focusSearch: boolean;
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
            size="large"
            name="keyword" aria-label={t('searchMovies')} autoComplete="off"
            placeholder={t('searchMovies')}
            defaultValue={keyword}
            onSearch={(value, _, info) => {
                if (!keyword && (info?.source === 'clear' || !value.trim())) return;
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
    focusSearch,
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

    const searchBox = React.useRef<HTMLDivElement>(null);
    const pathname = usePathname();
    const params = useSearchParams();
    const active = pathname !== '/' ? pathname : params.has('keyword') ? null
        : params.has('category') ? '/?category=' + params.get('category') : '/';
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
    const accountLinks = user ? [
        { href: '/profile', label: t('myProfile'), icon: <UserOutlined /> },
        { href: '/notifications', label: t('notifications'), icon: <BellOutlined /> },
        { href: '/favorites', label: t('myFavorites'), icon: <HeartOutlined /> },
        ...((user.role === 'ADMIN' || user.role === 'PUBLISHER') ?
            [{ href: '/my-resources', label: t('myResources'), icon: <CloudUploadOutlined /> }] : []),
        { href: '/devices', label: t('loginDevices'), icon: <DesktopOutlined /> },
        { href: '/invitations', label: t('invitationTitle'), icon: <MailOutlined /> },
    ] : [{ href: '/register', label: t('signUp'), icon: <UserAddOutlined /> }];
    const linkItem = ({ href, label, icon }: typeof navLinks[number]) => (
        <Link key={href} href={href} prefetch={false} onClick={onClose} aria-current={active === href ? 'page' : undefined}>
            <span aria-hidden>{icon}</span>
            {label}
            {href === '/notifications' && <Badge count={unreadCount} size="small" />}
        </Link>
    );

    return (
        <Drawer
            title={
                <div className="flex items-center gap-2">
                    <Image src="/yingwo.svg" alt="" width={28} height={28} unoptimized />
                    <span translate="no" className="text-xl font-bold">{t('siteName')}</span>
                </div>
            }
            placement="left"
            afterOpenChange={visible => {
                if (visible && focusSearch) searchBox.current?.querySelector('input')?.focus();
            }}
            open={open}
            onClose={onClose}
            styles={{ wrapper: { width: 'min(336px, 92vw)' }, body: { padding: '16px 0 max(20px, env(safe-area-inset-bottom))' } }}
        >
            <div ref={searchBox} className="px-4 mb-4">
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

            <nav className={styles.drawerLinks} aria-label={t('menu')}>
                {navLinks.map(linkItem)}
                <hr />
                {accountLinks.map(linkItem)}
                {user?.role === 'ADMIN' && (
                    <button type="button" onClick={onOpenSwitchModal}>
                        <SwapOutlined aria-hidden />{t('switchAccount')}
                    </button>
                )}
                {user && hasAdminBackup && (
                    <button type="button" onClick={onReturnAdmin}>
                        <SwapOutlined aria-hidden />{t('returnToAdmin')}
                    </button>
                )}
            </nav>
        </Drawer>
    );
}
