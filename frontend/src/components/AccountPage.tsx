import { useSyncExternalStore, type ReactNode } from 'react';
import Image from 'next/image';
import Link from 'next/link';
import { usePathname } from 'next/navigation';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '@/store/authStore';
import { accountLinks } from './accountLinks';
import styles from './AccountPage.module.css';

const subscribe = () => () => {};

// The server sees an anonymous visitor until the persisted account is available on the client.
export function useAccountHydrated() {
    return useSyncExternalStore(subscribe, () => true, () => false);
}

interface PageProps {
    title: ReactNode;
    description?: ReactNode;
    children: ReactNode;
    wide?: boolean;
    leading?: ReactNode;
    action?: ReactNode;
    publicPage?: boolean;
}

function AccountNavigation() {
    const { user } = useAuthStore();
    const { t } = useTranslation();
    const pathname = usePathname();
    const hydrated = useAccountHydrated();
    if (!hydrated || !user) return null;
    return (
        <nav className={styles.navigation} aria-label={t('library.accountNav')}>
            {accountLinks(t, user.role).map(({ href, label, icon }) => (
                <Link key={href} href={href} prefetch={false} aria-current={pathname === href ? 'page' : undefined}>
                    <span aria-hidden>{icon}</span>{label}
                </Link>
            ))}
        </nav>
    );
}

export function AccountPage({ title, description, children, wide, leading, action, publicPage }: PageProps) {
    return (
        <main className={`${styles.page} ${wide ? styles.wide : ''}`}>
            {!publicPage && <AccountNavigation />}
            <header className={styles.header}>
                {leading}
                <div className={styles.summary}>
                    <h1>{title}</h1>
                    {description && <div className={styles.description}>{description}</div>}
                </div>
                {action}
            </header>
            {children}
        </main>
    );
}

interface AccessProps {
    title: string;
    children: ReactNode;
    prompt: string;
    action: string;
    href: string;
    register?: boolean;
}

export function AccountAccess({ title, children, prompt, action, href, register }: AccessProps) {
    return (
        <main className={styles.access}>
            <div className={`${styles.admission} ${register ? styles.register : ''}`}>
                <div className={styles.cinema} aria-hidden="true" />
                <div className={styles.ticket}>
                    <header className={styles.brand}>
                        <Image src="/yingwo.svg" alt="" width={48} height={48} unoptimized />
                        <h1>{title}</h1>
                    </header>
                    {children}
                    <div className={styles.stub}>
                        {prompt} <Link href={href}>{action}</Link>
                    </div>
                </div>
            </div>
        </main>
    );
}

export function AccountGate({ title, description, leading, href, action, testId }: {
    testId?: string;
    title: string;
    description: string;
    leading: ReactNode;
    href: string;
    action: string;
}) {
    return (
        <main className={styles.gate} data-testid={testId}>
            {leading}
            <h1>{title}</h1>
            <p>{description}</p>
            <Link href={href}>{action}</Link>
        </main>
    );
}
