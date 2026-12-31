import { useSyncExternalStore, type ReactNode } from 'react';
import Image from 'next/image';
import Link from 'next/link';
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
}

export function AccountPage({ title, description, children, wide, leading, action }: PageProps) {
    return (
        <main className={`${styles.page} ${wide ? styles.wide : ''}`}>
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
            <div className={`${styles.ticket} ${register ? styles.register : ''}`}>
                <header className={styles.brand}>
                    <Image src="/yingwo.svg" alt="" width={60} height={60} unoptimized />
                    <h1>{title}</h1>
                </header>
                {children}
                <div className={styles.stub}>
                    {prompt} <Link href={href}>{action}</Link>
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
