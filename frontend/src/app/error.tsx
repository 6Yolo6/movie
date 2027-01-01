'use client';

import PageNotice from '@/components/PageNotice';

export default function ErrorPage({ reset }: { reset: () => void }) {
    return <PageNotice title="library.pageError" retry={reset} />;
}
