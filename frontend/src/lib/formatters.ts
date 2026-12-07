const RELATIVE_TIME_UNITS: { unit: Intl.RelativeTimeFormatUnit; seconds: number }[] = [
    { unit: 'year', seconds: 31536000 },
    { unit: 'month', seconds: 2592000 },
    { unit: 'week', seconds: 604800 },
    { unit: 'day', seconds: 86400 },
    { unit: 'hour', seconds: 3600 },
    { unit: 'minute', seconds: 60 },
    { unit: 'second', seconds: 1 },
];

const rtfCache = new Map<string, Intl.RelativeTimeFormat>();

function resolveLocale(language?: string): string {
    const normalized = (language || 'en').toLowerCase();
    if (normalized === 'zh' || normalized === 'cn' || normalized.startsWith('zh-')) {
        return 'zh-CN';
    }
    return 'en';
}

function getRelativeTimeFormatter(locale: string): Intl.RelativeTimeFormat {
    let formatter = rtfCache.get(locale);
    if (!formatter) {
        formatter = new Intl.RelativeTimeFormat(locale, { numeric: 'auto' });
        rtfCache.set(locale, formatter);
    }
    return formatter;
}

export function formatRelativeTime(value: string | number | Date, language?: string): string {
    const date = value instanceof Date ? value : new Date(value);
    if (Number.isNaN(date.getTime())) {
        return '-';
    }
    const diffSeconds = Math.round((date.getTime() - Date.now()) / 1000);
    const absSeconds = Math.abs(diffSeconds);
    const locale = resolveLocale(language);
    const formatter = getRelativeTimeFormatter(locale);

    if (absSeconds < 45) {
        return formatter.format(0, 'second');
    }
    for (const { unit, seconds } of RELATIVE_TIME_UNITS) {
        if (absSeconds >= seconds || unit === 'second') {
            return formatter.format(Math.round(diffSeconds / seconds), unit);
        }
    }
    return formatter.format(0, 'second');
}

export function formatDateTime(value?: string | number | Date | null, fallback = '-'): string {
    if (value === null || value === undefined || value === '') {
        return fallback;
    }
    const date = value instanceof Date ? value : new Date(value);
    if (Number.isNaN(date.getTime())) {
        return typeof value === 'string' ? value : fallback;
    }
    return date.toLocaleString();
}
