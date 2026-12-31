import { useEffect, useState } from 'react';
import { api } from '@/lib/api';

type Result<T> = { url: string; revision: number; records: T[]; total: number; failed?: boolean };

// Refresh always uses the current filters, even when an older edit or background job just finished.
export default function useAdminPage<T>(url: string, token: string | null, single = false) {
    const [revision, setRevision] = useState(0);
    const [snapshot, setSnapshot] = useState<Result<T>>();
    const current = snapshot?.url === url && snapshot.revision === revision ? snapshot : undefined;
    useEffect(() => {
        if (!token) return;
        const controller = new AbortController();
        const { signal } = controller;
        void (async () => {
            try {
                const response = await api(url, { signal, cache: 'no-store' });
                if (!response.ok) throw new Error('List unavailable');
                const data = await response.json();
                const { records, total } = single ? { records: [data], total: 1 } : data;
                if (!Array.isArray(records) || !Number.isSafeInteger(total) || total < 0) throw new Error('Invalid page');
                if (!signal.aborted) setSnapshot({ url, revision, records, total });
            } catch {
                if (!signal.aborted) setSnapshot({ url, revision, records: [], total: 0, failed: true });
            }
        })();
        return () => controller.abort();
    }, [url, revision, token, single]);

    return {
        records: current?.records ?? [], total: current?.total ?? 0, loading: Boolean(token && !current),
        failed: !token || current?.failed, refresh: () => setRevision(value => value + 1),
    };
}
