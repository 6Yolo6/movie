'use client';

import { useTranslation } from 'react-i18next';
import { AccountPage } from '@/components/AccountPage';
import styles from '@/components/AccountPage.module.css';
import CommentSection from '@/components/CommentSection';

export default function MessagesPage() {
    const { t } = useTranslation();

    return (
        <AccountPage publicPage title={t('messageBoard')} description={t('messageBoardHint')}>
            <div className={styles.panel}>
                <CommentSection relateId="message-board" allowTypeSelect />
            </div>
        </AccountPage>
    );
}
