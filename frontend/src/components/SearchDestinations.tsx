import Link from 'next/link';
import { CloudDownloadOutlined, RobotOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import styles from './Navbar.module.css';

export default function SearchDestinations({ keyword, close }: { keyword: string; close: () => void }) {
    const { t } = useTranslation();
    const input = keyword.trim();
    if (!input) return null;
    const query = '?' + new URLSearchParams({ q: input });
    return (
        <div className={styles.destinations} role="group" aria-label={t('library.useTitle')}>
            <Link href={'/resource-search' + query} prefetch={false} onNavigate={close}>
                <CloudDownloadOutlined aria-hidden />{t('navSearchResources')}
            </Link>
            <Link href={'/ai-assistant' + query} prefetch={false} onNavigate={close}>
                <RobotOutlined aria-hidden />{t('library.assistant')}
            </Link>
        </div>
    );
}
