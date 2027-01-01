import { useEffect, useMemo, useState } from 'react';
import { api, unwrapEnvelope } from '@/lib/api';

// Refresh always uses the current filters, even when an older edit or background job just finished.
export default function useAdminPage<T>(url: string, token: string | null, single = false) {
    const [revision, setRevision] = useState(0);
    const request = useMemo(() => ({ url, token, single, revision }), [url, token, single, revision]);
    const [snapshot, setSnapshot] = useState<{ request: typeof request; records: T[]; total: number; failed?: boolean }>();
    const current = snapshot?.request === request ? snapshot : undefined;
    useEffect(() => {
        if (!request.token) return;
        const controller = new AbortController();
        const { signal } = controller;
        void (async () => {
            try {
                const response = await api(request.url, { signal, cache: 'no-store' });
                if (!response.ok) throw new Error('List unavailable');
                const data = unwrapEnvelope(await response.json());
                const { records, total } = request.single ? { records: [data], total: 1 } : data;
                if (!Array.isArray(records) || !Number.isSafeInteger(total) || total < 0) throw new Error('Invalid page');
                if (!signal.aborted) setSnapshot({ request, records, total });
            } catch {
                if (!signal.aborted) setSnapshot({ request, records: [], total: 0, failed: true });
            }
        })();
        return () => controller.abort();
    }, [request]);

    return {
        records: current?.records ?? [], total: current?.total ?? 0, loading: Boolean(token && !current),
        failed: !token || current?.failed, refresh: () => setRevision(value => value + 1),
    };
}
