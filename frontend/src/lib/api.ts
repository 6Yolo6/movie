// API base URL configurable via NEXT_PUBLIC_API_URL env var.
// Dev: set in frontend/.env.local (e.g. http://localhost:8880)
// Prod: leave empty to use relative URLs (served via reverse proxy)
const API_BASE = process.env.NEXT_PUBLIC_API_URL || '';
const AUTH_STORAGE_KEY = 'auth-storage';

let authTokenGetter: (() => string | null) | null = null;

export function registerAuthTokenGetter(getter: () => string | null): void {
    authTokenGetter = getter;
}

// An unavailable store cannot confirm a sign-out. An accessible but cleared store can.
function readPersistedAuthToken(): string | null | undefined {
    if (typeof window === 'undefined') return undefined;

    try {
        const raw = window.localStorage.getItem(AUTH_STORAGE_KEY);
        if (!raw) {
            return null;
        }

        const persisted = JSON.parse(raw) as { state?: { token?: unknown } };
        const token = persisted?.state?.token;
        return typeof token === 'string' && token.trim() ? token : null;
    } catch {
        return undefined;
    }
}

function getAuthToken(): string | null {
    if (authTokenGetter) {
        const token = authTokenGetter();
        return typeof token === 'string' && token.trim() ? token : null;
    }
    return readPersistedAuthToken() ?? null;
}

// Zustand updates this tab immediately. A different tab may have changed the persisted login since the request began.
export function isCurrentAuthToken(token: string | null): boolean {
    if (getAuthToken() !== token) return false;
    const persisted = readPersistedAuthToken();
    return persisted === undefined || persisted === token;
}

export async function api(path: string, options: RequestInit = {}): Promise<Response> {
    const { headers: customHeaders, ...rest } = options;
    const headers = new Headers(customHeaders);
    const isFormData = typeof FormData !== 'undefined' && options.body instanceof FormData;

    if (!isFormData && !headers.has('Content-Type')) {
        headers.set('Content-Type', 'application/json');
    }

    // Callers may still supply an explicit Authorization header. Otherwise, use
    // the token persisted by the Zustand auth store so new pages cannot
    // accidentally issue unauthenticated requests after a browser refresh.
    if (!headers.has('Authorization') && !path.startsWith('/api/auth/login')) {
        const token = getAuthToken();
        if (token) {
            headers.set('Authorization', `Bearer ${token}`);
        }
    }

    const response = await fetch(`${API_BASE}${path}`, {
        ...rest,
        headers,
    });

    if (response.status === 401 && typeof window !== 'undefined' && !path.startsWith('/api/auth/login')) {
        // A request may finish after logout, an account switch, or a login in another tab.
        const current = getAuthToken();
        if (options.signal?.aborted || headers.get('Authorization') !== (current ? `Bearer ${current}` : null)
            || !isCurrentAuthToken(current)) return response;
        try { window.localStorage.removeItem(AUTH_STORAGE_KEY); } catch { /* Storage may be disabled. */ }
        window.dispatchEvent(new Event('auth:unauthorized'));

        if (!window.location.pathname.startsWith('/login')) {
            const redirect = encodeURIComponent(`${window.location.pathname}${window.location.search}`);
            window.location.href = `/login?redirect=${redirect}`;
        }
    }

    return response;
}

export async function readApiError(response: Response, fallback = 'Operation failed'): Promise<string> {
    try {
        const contentType = response.headers.get('content-type') || '';
        if (contentType.includes('application/json')) {
            const data = await response.json();
            return data?.message || data?.error || fallback;
        }
        if (contentType.includes('text/html')) {
            return response.status >= 500 ? '服务暂时不可用，请稍后重试' : fallback;
        }
        const text = await response.text();
        return text || fallback;
    } catch {
        return fallback;
    }
}

export interface ApiEnvelope<T> {
    code?: number;
    message?: string;
    data: T;
}

export function unwrapEnvelope<T>(payload: ApiEnvelope<T> | T): T {
    if (payload && typeof payload === 'object' && 'data' in payload) {
        return (payload as ApiEnvelope<T>).data;
    }
    return payload as T;
}

// Keep the caller's navigation signal distinct so a timeout can offer a retry.
export function timedReadSignal(cancel: AbortSignal) {
    if (typeof AbortSignal.any !== 'function' || typeof AbortSignal.timeout !== 'function') return cancel;
    return AbortSignal.any([cancel, AbortSignal.timeout(15_000)]);
}

export class ApiError extends Error {
    constructor(readonly status: number, message: string) {
        super(message);
    }
}

export async function apiJson<T>(path: string, options: RequestInit = {}, fallbackError = 'Operation failed'): Promise<T> {
    const response = await api(path, options);
    if (!response.ok) {
        throw new ApiError(response.status, await readApiError(response, fallbackError));
    }
    return unwrapEnvelope<T>(await response.json());
}
