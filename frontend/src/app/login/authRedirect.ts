/** Keep one local destination across the login and registration forms. */
export function safeRedirectPath(value: string | null): string {
    if (!value?.startsWith('/') || value.startsWith('//') || /[\\\r\n\t]/.test(value)) return '/';
    const { pathname, search, hash } = new URL(value, 'https://local.invalid');
    if (pathname.startsWith('//') || /^\/(login|register)\/?$/.test(pathname)) return '/';
    return pathname + search + hash;
}

export function authHref(page: '/login' | '/register', value: string | null): string {
    const target = safeRedirectPath(value);
    return target === '/' ? page : page + '?redirect=' + encodeURIComponent(target);
}
