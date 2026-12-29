'use client';

import React, { useEffect, useRef, useState } from 'react';
import Link from 'next/link';
import { App, Drawer, Spin } from 'antd';
import {
    AppstoreOutlined, AuditOutlined, BranchesOutlined, CloudDownloadOutlined, CloudSyncOutlined,
    CommentOutlined, DashboardOutlined, FlagOutlined, RobotOutlined, SettingOutlined, TeamOutlined, VideoCameraOutlined,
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

function AdminNavigation() {
    const pathname = usePathname();
    const { t } = useTranslation();
    const [open, setOpen] = useState(false);
    const all = sections.flatMap(section => section.links);
    const current = all.find(link => pathname === '/admin/' + link.path);
    const linkTo = ({ path, label, Icon }: typeof all[number]) => (
        <Link key={path} href={'/admin/' + path} prefetch={false} className={styles.link}
            aria-current={current?.path === path ? 'page' : undefined} onClick={() => setOpen(false)}>
            <Icon aria-hidden /> {t(label)}
        </Link>
    );
    const menu = (
        <nav aria-label={t('adminNav.title')} className={styles.menu}>
            {sections.map(({ title, links }) => (
                <div key={title}>
                    <h2>{t(title)}</h2>
                    {links.map(linkTo)}
                </div>
            ))}
        </nav>
    );
    const shortcuts = all.slice(0, 2);
    if (current && !shortcuts.includes(current)) shortcuts[1] = current;

    return (
        <>
            <aside className={styles.rail}>{menu}</aside>
            <nav className={styles.shortcuts} aria-label={t('adminNav.shortcuts')}>
                <button type="button" className={styles.link} onClick={() => setOpen(true)} aria-expanded={open}>
                    <AppstoreOutlined aria-hidden /> {t('adminNav.all')}
                </button>
                {shortcuts.map(linkTo)}
            </nav>
            <Drawer title={t('adminNav.title')} placement="left" open={open} onClose={() => setOpen(false)}
                styles={{ wrapper: { width: 'min(320px, 92vw)' }, body: { padding: 12 } }}>
                {menu}
            </Drawer>
        </>
    );
}

export default function AdminLayout({ children }: { children: React.ReactNode }) {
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
            <div className={styles.workspace}>{children}</div>
        </div>
    );
}
