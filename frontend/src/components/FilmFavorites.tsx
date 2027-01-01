'use client';

import { createContext, useContext, useEffect, useRef, useState, type ReactNode } from 'react';
import { App, Button } from 'antd';
import { HeartFilled, HeartOutlined, LoadingOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { apiJson } from '@/lib/api';
import { useAuthStore } from '@/store/authStore';
import styles from './MovieCard.module.css';

type Selection = {
    saved: Map<string, boolean>;
    pending: Set<string>;
    change: (id: string, desired: boolean) => void;
};

const Favorites = createContext<Selection | null>(null);

export function SaveFilm({ id, title }: { id: string; title: string }) {
    const selection = useContext(Favorites);
    const { t } = useTranslation();
    const saved = selection?.saved.get(id);
    if (!selection || saved === undefined) return null;
    const pending = selection.pending.has(id);
    const label = t(saved ? 'library.unsave' : 'library.save', { title });
    const Icon = pending ? LoadingOutlined : saved ? HeartFilled : HeartOutlined;
    return (
        <button type="button" className={styles.save} aria-label={label} title={label}
            aria-pressed={saved} aria-busy={pending} aria-disabled={pending}
            onClick={() => selection.change(id, !saved)}>
            <Icon aria-hidden />
        </button>
    );
}

interface Props {
    ids: string[];
    children: ReactNode;
}

// Account changes discard the entire private selection and abort old reads and writes.
export default function FilmFavorites({ ids, children }: Props) {
    const { user, token } = useAuthStore();
    if (!user || !token) return children;
    return <AccountFavorites key={user.id} ids={ids}>{children}</AccountFavorites>;
}

function AccountFavorites({ ids, children }: Props) {
    const { t } = useTranslation();
    const { message } = App.useApp();
    const [saved, setSaved] = useState(new Map<string, boolean>());
    const [pending, setPending] = useState(new Set<string>());
    const [failed, setFailed] = useState(false);
    const [attempt, setAttempt] = useState(0);
    const writes = useRef(new Map<string, AbortController>());
    // Movie ids can contain punctuation. Preserve them without a delimiter-based key.
    const batch = JSON.stringify([...new Set(ids)].filter(id => !saved.has(id)).slice(0, 100));

    useEffect(() => {
        const missing: string[] = JSON.parse(batch);
        if (!missing.length) return;
        const controller = new AbortController();
        const { signal } = controller;
        apiJson<string[]>('/api/favorites/selected', { method: 'POST', body: batch, signal })
            .then(result => {
                if (signal.aborted) return;
                if (!Array.isArray(result)) throw new Error('Invalid favorite selection');
                const selected = new Set(result);
                setFailed(false);
                setSaved(previous => {
                    const next = new Map(previous);
                    for (const id of missing) next.set(id, selected.has(id));
                    return next;
                });
            })
            .catch(() => { if (!signal.aborted) setFailed(true); });
        return () => controller.abort();
    }, [batch, attempt]);

    useEffect(() => {
        const requests = writes.current;
        return () => {
            requests.forEach(request => request.abort());
            requests.clear();
        };
    }, []);

    const change = async (id: string, desired: boolean) => {
        if (writes.current.has(id)) return;
        const controller = new AbortController();
        writes.current.set(id, controller);
        setPending(new Set(writes.current.keys()));
        const params = new URLSearchParams({ movieId: id, favorited: String(desired) });
        try {
            const result = await apiJson<{ favorited: boolean }>('/api/favorites/toggle?' + params, {
                method: 'POST', signal: controller.signal,
            });
            if (controller.signal.aborted) return;
            if (typeof result.favorited !== 'boolean') throw new Error('Invalid favorite state');
            setSaved(previous => new Map(previous).set(id, result.favorited));
            message.success(t(result.favorited ? 'favoriteAdded' : 'favoriteRemoved'));
        } catch {
            if (controller.signal.aborted) return;
            // The write may have landed. Read the actual state before the next click.
            setSaved(previous => {
                const next = new Map(previous);
                next.delete(id);
                return next;
            });
            message.error(t('operationFailed'));
        } finally {
            if (writes.current.get(id) === controller) {
                writes.current.delete(id);
                setPending(new Set(writes.current.keys()));
            }
        }
    };

    return (
        <Favorites.Provider value={{ saved, pending, change }}>
            {failed && batch !== '[]' && <div className="mb-2 text-right" role="status">
                <Button type="link" onClick={() => { setFailed(false); setAttempt(n => n + 1); }}>{t('library.favoriteRetry')}</Button>
            </div>}
            {children}
        </Favorites.Provider>
    );
}
