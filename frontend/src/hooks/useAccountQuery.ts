import { useEffect, useEffectEvent, useMemo, useRef, useState } from 'react';
import { App } from 'antd';
import { useTranslation } from 'react-i18next';
import { apiJson } from '@/lib/api';
import { useAuthStore } from '@/store/authStore';

// Never render the preceding account's or filter's response while the next read is pending.
export function useAccountQuery<T>(path: string, onReceive: (data: T) => void) {
    const token = useAuthStore(state => state.token);
    const [revision, setRevision] = useState(0);
    const request = useMemo(() => ({ path, token, revision }), [path, token, revision]);
    const [result, setResult] = useState<{ request: typeof request; data?: T; failed?: boolean }>();
    const receive = useEffectEvent(onReceive);

    useEffect(() => {
        if (!request.token) return;
        const controller = new AbortController();
        const { signal } = controller;
        apiJson<T>(request.path, { signal })
            .then(data => {
                if (signal.aborted) return;
                receive(data);
                setResult({ request, data });
            })
            .catch(() => {
                if (!signal.aborted) setResult({ request, failed: true });
            });
        return () => controller.abort();
    }, [request]);

    const current = result?.request === request ? result : undefined;
    return { data: current?.data, failed: current?.failed, refresh: () => setRevision(value => value + 1) };
}

// One write per view. Filter changes do not interrupt a write, switching accounts does.
export function useAccountAction<Key extends number | string>() {
    const { message } = App.useApp();
    const { t } = useTranslation();
    const token = useAuthStore(state => state.token);
    const active = useRef<AbortController | null>(null);
    const [pending, setPending] = useState<Key>();
    useEffect(() => () => active.current?.abort(), [token]);

    const run = async (key: Key, action: (signal: AbortSignal) => Promise<void>) => {
        if (active.current || !token || token !== useAuthStore.getState().token) return;
        const controller = new AbortController();
        active.current = controller;
        setPending(key);
        try {
            await action(controller.signal);
        } catch {
            if (!controller.signal.aborted) message.error(t('networkError'));
        } finally {
            active.current = null;
            setPending(undefined);
        }
    };
    return { pending, run };
}
