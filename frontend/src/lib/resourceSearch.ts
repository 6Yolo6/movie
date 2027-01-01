export type SearchMode = 'DISK' | 'MAGNET';
export type SearchLinkType = SearchMode | 'TORRENT' | 'ONLINE';
export interface SearchLink { url: string; name: string; type?: SearchLinkType; }
export interface SearchTurn {
    id: string;
    mode: SearchMode;
    current?: number;
    pages?: number;
    command: string;
    label: string;
    status: 'pending' | 'done' | 'error';
    reply: string;
    links: SearchLink[];
    createdAt: number;
    expiresAt?: number;
}
export type ReplyPart = { type: 'text'; text: string } | {
    type: 'choice'; command: string; title: string; badge?: string; kind: 'movie' | 'resource';
};

export const MAX_SEARCH_TURNS = 20;
const EXPIRED_MATERIAL_REPLY = '资料临时分享已到期，请重新搜索获取新的自有分享。';

function materialExpiry(reply: string, createdAt: number): number | undefined {
    const full = reply.match(/临时分享至北京时间 (\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})/);
    if (full) {
        const expiry = Date.parse(full[1].replace(' ', 'T') + '+08:00');
        return Number.isFinite(expiry) ? expiry : undefined;
    }
    const time = reply.match(/临时分享至北京时间 (\d{2}:\d{2}:\d{2})/);
    if (!time) return undefined;
    const parts = new Intl.DateTimeFormat('en-CA', {
        timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
    }).formatToParts(createdAt);
    const values = Object.fromEntries(parts.map(part => [part.type, part.value]));
    let expiry = Date.parse(values.year + '-' + values.month + '-' + values.day + 'T' + time[1] + '+08:00');
    if (!Number.isFinite(expiry)) return undefined;
    if (expiry < createdAt) expiry += 24 * 60 * 60 * 1000;
    return expiry;
}

export function expireSearchTurn(turn: SearchTurn, now = Date.now()): SearchTurn {
    if (turn.expiresAt === undefined || now < turn.expiresAt) return turn;
    return { ...turn, expiresAt: undefined, reply: EXPIRED_MATERIAL_REPLY, links: [] };
}

const magnetHash = /^magnet:\?xt=urn:btih:([0-9a-f]{40}|[a-z2-7]{32})(?:&|$)/i;

export function safeSearchLinks(value: unknown, mode: SearchMode = 'DISK'): SearchLink[] {
    if (!Array.isArray(value)) return [];
    const seen = new Set<string>();
    return value.flatMap(item => {
        if (!item || typeof item.url !== 'string' || item.url.length > 4096) return [];
        let key = item.url;
        if (mode === 'MAGNET') {
            const match = magnetHash.exec(item.url);
            if (!match || /[\s\p{Cc}\p{Cf}<>]/u.test(item.url)) return [];
            key = match[1].toUpperCase();
        }
        if (seen.has(key)) return [];
        try {
            const url = new URL(item.url);
            if (!['https:', 'http:', 'magnet:'].includes(url.protocol)) return [];
            seen.add(key);
            const provider = url.hostname === 'pan.quark.cn' ? '夸克分享'
                : url.hostname === 'pan.xunlei.com' ? '迅雷分享' : url.hostname === 'pan.baidu.com' ? '百度网盘分享' : url.protocol === 'magnet:' ? '磁力链接' : '资源链接';
            const name = typeof item.name === 'string' && !/^资源链接\s*\d+$/.test(item.name)
                ? item.name.slice(0, 160) : provider;
            const type: SearchLinkType = url.protocol === 'magnet:' ? 'MAGNET'
                : ['DISK', 'MAGNET', 'TORRENT', 'ONLINE'].includes(item.type) ? item.type
                    : /磁力|种子/.test(name) ? 'TORRENT' : 'DISK';
            return [{ url: item.url, name, type }];
        } catch { return []; }
    }).slice(0, 10);
}

/** Keep prose and labels readable; validated addresses are rendered as links in resource cards. */
export function stripSearchUrls(text: string): string {
    return text.replace(/(?:https?:\/\/|magnet:\?)[^\s<>]+/gi, '').replace(/\n[ \t]*\n(?:[ \t]*\n)+/g, '\n\n');
}

/** Only turn the backend's explicit candidate sections into commands, never arbitrary numbered text. */
export function parseSearchReply(reply: string, mode: SearchMode = 'DISK') {
    const parts: ReplyPart[] = [];
    let kind: 'movie' | 'resource' | null = null;
    let sawChoice = false;
    const text = (line: string) => {
        const last = parts[parts.length - 1];
        if (last?.type === 'text') last.text += '\n' + line;
        else parts.push({ type: 'text', text: line });
    };
    for (const line of stripSearchUrls(reply).split(/\r?\n/)) {
        if (line === '请选择要搜索的影片：') {
            kind = 'movie'; text('找到这些影片，点击选择：'); continue;
        }
        if (mode === 'DISK' && (/^请选择资源（/.test(line) || line === '如需其他版本或网盘，请继续回复下面的资源序号：')) {
            kind = 'resource'; text('选择一个资源版本：'); continue;
        }
        const match = kind && line.match(/^(\d{1,2})\.\s+(.+)$/);
        if (match && Number(match[1]) >= 1 && Number(match[1]) <= 30) {
            const badge = match[2].match(/\s+\[([^\]]+)\]$/);
            parts.push({ type: 'choice', command: match[1], title: badge ? match[2].slice(0, badge.index) : match[2], badge: badge?.[1], kind: kind! });
            sawChoice = true; continue;
        }
        if (kind) kind = null;
        if (sawChoice && line === '直接回复序号即可，例如：1') continue;
        if (line.startsWith('还可以继续选择其他资源：回复当前页序号')) continue;
        text(line);
    }
    const page = reply.match(/当前第\s*(\d+)\/(\d+)\s*页/);
    const current = page ? Number(page[1]) : 0;
    const total = page ? Number(page[2]) : 0;
    const hasContinuation = mode === 'DISK' && reply.includes('还可以继续选择其他资源：回复当前页序号');
    const libraryFirst = mode === 'DISK' && reply.includes('需要其他版本或网盘，可点击“搜索其他资源”继续。');
    return {
        parts: parts.filter(part => part.type !== 'text' || part.text.trim()),
        hasChoices: sawChoice,
        hasMoreResources: (hasContinuation || libraryFirst) && !sawChoice,
        libraryFirst,
        page: hasContinuation && current > 0 && current <= total ? { current, total } : null,
    };
}

type SearchResult = Pick<SearchTurn, 'links' | 'current' | 'pages' | 'expiresAt'>;

export function searchResult(mode: SearchMode, result: Partial<SearchResult>): SearchResult {
    const links = safeSearchLinks(result.links, mode);
    const { current, pages, expiresAt } = result;
    if (mode === 'MAGNET') {
        if (current && pages && Number.isSafeInteger(current) && Number.isSafeInteger(pages)
            && current > 0 && current <= pages) return { links, current, pages };
        return { links };
    }
    return { links, expiresAt: Number.isFinite(expiresAt) ? expiresAt : undefined };
}

export function readSearchHistory(raw: string | null): SearchTurn[] {
    try {
        const value: unknown = JSON.parse(raw || '[]');
        if (!Array.isArray(value)) return [];
        return value.filter(item => item && typeof item.id === 'string' && item.id.length <= 100
            && (item.mode === undefined || item.mode === 'DISK' || item.mode === 'MAGNET')
            && typeof item.command === 'string' && typeof item.label === 'string'
            && ['pending', 'done', 'error'].includes(item.status) && typeof item.reply === 'string'
            && typeof item.createdAt === 'number' && Number.isFinite(item.createdAt))
            .slice(-MAX_SEARCH_TURNS).map(item => {
                const mode: SearchMode = item.mode ?? 'DISK';
                const reply = item.reply.slice(0, 20000);
                const createdAt = item.createdAt;
                const result = searchResult(mode, item);
                if (mode === 'DISK') result.expiresAt ??= materialExpiry(reply, createdAt);
                return expireSearchTurn({
                    id: item.id, command: item.command.slice(0, 80), label: item.label.slice(0, 200),
                    status: item.status, mode, reply, createdAt, ...result,
                });
            });
    } catch { return []; }
}
