'use client';

import { useState, useSyncExternalStore } from 'react';
import Image from 'next/image';
import Link from 'next/link';
import { Modal } from 'antd';
import { MailOutlined, MessageOutlined, QqOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import styles from './SiteFooter.module.css';

const CONTACT_EMAIL = '2031798793@qq.com';
const subscribe = () => () => {};

export default function SiteFooter() {
    const [contactOpen, setContactOpen] = useState(false);
    const { t, i18n } = useTranslation();
    // Match the server's default language until hydration finishes.
    const hydrated = useSyncExternalStore(subscribe, () => true, () => false);
    const text = (key: string) => t(key, { lng: hydrated ? i18n.language : 'en' });
    const linkClass = styles.link;

    return (
        <>
            <footer className={styles.footer}>
                <div className={styles.inner}>
                    <button
                        type="button"
                        className={`${linkClass} cursor-pointer`}
                        onClick={() => setContactOpen(true)}
                        aria-haspopup="dialog"
                        aria-expanded={contactOpen}
                    >
                        <MailOutlined aria-hidden />
                        {text('contactUs')}
                    </button>
                    <span aria-hidden className={styles.divider} />
                    <Link href="/messages" className={linkClass}>
                        <MessageOutlined aria-hidden />
                        {text('messageBoard')}
                    </Link>
                </div>
                <p className={styles.legal}>
                    {text('tvmazeAttribution')}{' '}
                    <a href="https://www.tvmaze.com" target="_blank" rel="noopener noreferrer" className="hover:underline">TVmaze</a>
                    {' · '}
                    <a href="https://creativecommons.org/licenses/by-sa/4.0/" target="_blank" rel="noopener noreferrer" className="hover:underline">CC BY-SA 4.0</a>
                </p>
            </footer>

            <Modal
                title={text('contactUs')}
                open={contactOpen}
                onCancel={() => setContactOpen(false)}
                footer={null}
                width={420}
                centered
                styles={{ body: { maxHeight: 'calc(100dvh - 160px)', overflowY: 'auto' } }}
            >
                <div className={styles.contactBody}>
                    <div>
                        <p className={styles.contactTitle}>
                            <QqOutlined aria-hidden />
                            {text('contactQqPriority')}
                        </p>
                        <p className={styles.contactHint}>{text('contactQqHint')}</p>
                    </div>
                    <Image
                        src="/images/qq-group.jpg"
                        alt={text('contactQqQrAlt')}
                        width={1327}
                        height={2359}
                        unoptimized
                        className={styles.qr}
                    />
                    <div className={styles.emailBox}>
                        <a href={`mailto:${CONTACT_EMAIL}`} className={styles.email}>
                            <MailOutlined aria-hidden />
                            {CONTACT_EMAIL}
                        </a>
                        <p className={styles.contactHint}>{text('contactEmailHint')}</p>
                    </div>
                </div>
            </Modal>
        </>
    );
}
