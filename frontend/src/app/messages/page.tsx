'use client';

import { useTranslation } from 'react-i18next';
import { AccountPage } from '@/components/AccountPage';
import CommentSection from '@/components/CommentSection';

export default function MessagesPage() {
    const { t } = useTranslation();

    return (
        <AccountPage title={t('messageBoard')} description={t('messageBoardHint')}>
            <CommentSection relateId="message-board" allowTypeSelect />
        </AccountPage>
    );
}
