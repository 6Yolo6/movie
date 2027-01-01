import { useEffect, useRef, useState } from 'react';
import { useRouter } from 'next/navigation';
import { App } from 'antd';
import { HeartFilled, HeartOutlined, LoadingOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { api, readApiError } from '@/lib/api';
import { useAuthStore } from '@/store/authStore';

type Favorite = { favorited: boolean; count: number };

async function readFavorite(response: Response, signedIn: boolean): Promise<Favorite> {
    if (!response.ok) throw new Error('Favorite request failed');
    const data = await response.json();
    if (!Number.isSafeInteger(data?.count) || data.count < 0 || (signedIn && typeof data.favorited !== 'boolean')) {
        throw new Error('Invalid favorite response');
    }
    return { count: data.count, favorited: signedIn && data.favorited };
}

function FavoriteAction({ movieId, signedIn }: { movieId: string; signedIn: boolean }) {
    const { t } = useTranslation();
    const { message } = App.useApp();
    const router = useRouter();
    const [favorite, setFavorite] = useState<Favorite | null>(null);
    const [failed, setFailed] = useState(false);
    const [attempt, setAttempt] = useState(0);
    const [saving, setSaving] = useState(false);
    const pending = useRef<AbortController | null>(null);
    const query = '?movieId=' + encodeURIComponent(movieId);

    useEffect(() => {
        const controller = new AbortController();
        const path = signedIn ? '/api/favorites/check' : '/api/favorites/count';
        api(path + query, { signal: controller.signal })
            .then(response => readFavorite(response, signedIn))
            .then(result => { if (!controller.signal.aborted) setFavorite(result); })
            .catch(() => { if (!controller.signal.aborted && signedIn) setFailed(true); });
        return () => {
            controller.abort();
            pending.current?.abort();
            pending.current = null;
        };
    }, [query, signedIn, attempt]);

    const busy = signedIn && ((!favorite && !failed) || saving);
    const handleClick = async () => {
        if (!signedIn) {
            const returnPath = window.location.pathname + window.location.search + '#movie-favorite';
            router.push('/login?redirect=' + encodeURIComponent(returnPath));
            return;
        }
        if (busy || pending.current) return;
        // A failed request may have reached the server. Recheck before toggling again.
        if (failed) {
            setFailed(false);
            setFavorite(null);
            setAttempt(value => value + 1);
            return;
        }
        const controller = new AbortController();
        pending.current = controller;
        setSaving(true);
        try {
            const response = await api('/api/favorites/toggle' + query + '&favorited=' + !favorite?.favorited, { method: 'POST', signal: controller.signal });
            if (!response.ok) {
                const reason = await readApiError(response, t('operationFailed'));
                if (!controller.signal.aborted) {
                    setFailed(true);
                    message.error(reason);
                }
                return;
            }
            const result = await readFavorite(response, true);
            if (!controller.signal.aborted) {
                setFavorite(result);
                message.success(t(result.favorited ? 'favoriteAdded' : 'favoriteRemoved'));
            }
        } catch {
            if (!controller.signal.aborted) {
                setFailed(true);
                message.error(t('networkError'));
            }
        } finally {
            if (pending.current === controller) {
                pending.current = null;
                setSaving(false);
            }
        }
    };

    const Icon = busy ? LoadingOutlined : failed ? ReloadOutlined : favorite?.favorited ? HeartFilled : HeartOutlined;
    return (
        <button type="button" id="movie-favorite" onClick={handleClick}
            aria-pressed={signedIn && !failed ? favorite?.favorited : undefined}
            aria-disabled={busy} aria-busy={busy} title={!signedIn ? t('loginRequired') : undefined}>
            <Icon aria-hidden />
            {t(favorite?.favorited && !failed ? 'library.saved' : 'favorite')}{failed ? ' ' + t('retry') : favorite?.count ? ' ' + favorite.count : ''}
        </button>
    );
}

export default function FavoriteButton({ movieId }: { movieId: string }) {
    const { token, user } = useAuthStore();
    return <FavoriteAction key={token ? user?.id ?? 'member' : 'guest'} movieId={movieId} signedIn={!!token} />;
}
