export type ResourceLinkStatus = 'NORMAL' | 'INVALID' | 'SUSPECTED_INVALID' | 'UNKNOWN';
export type ResourceStatusFilter = ResourceLinkStatus | 'all';

export interface ResourceMonitorSummary {
    total: number;
    normal: number;
    invalid: number;
    suspectedInvalid: number;
    unknown: number;
}

export interface ResourceMonitorRecord {
    id: number | string;
    movieId?: number | string | null;
    movieTitle?: string | null;
    movieCategory?: string | null;
    name?: string | null;
    type?: string | null;
    provider?: string | null;
    url?: string | null;
    linkStatus: ResourceLinkStatus;
    status?: string | null;
    auditStatus?: number | string | null;
    source?: string | null;
    sourceRef?: string | null;
    validatedAt?: unknown;
    lastCheckError?: string | null;
    createdAt?: unknown;
    updatedAt?: unknown;
    gyingMovieKey?: string | null;
}

export interface ResourceMonitorPage {
    summary: ResourceMonitorSummary;
    records: ResourceMonitorRecord[];
    total: number;
    page: number;
    size: number;
    pages: number;
}

export interface ResourceMonitorQuery {
    provider: string;
    keyword: string;
    linkStatus: ResourceStatusFilter;
    page: number;
    size: number;
}

const RESOURCE_STATUSES = new Set<ResourceLinkStatus>(['NORMAL', 'INVALID', 'SUSPECTED_INVALID', 'UNKNOWN']);

export function normalizeResourceLinkStatus(value: unknown): ResourceLinkStatus {
    const status = String(value ?? '').trim().toUpperCase() as ResourceLinkStatus;
    return RESOURCE_STATUSES.has(status) ? status : 'UNKNOWN';
}

function nonNegativeInteger(value: unknown, field: string): number {
    if ((typeof value !== 'number' && typeof value !== 'string') || value === '') {
        throw new Error(`Invalid resource monitor ${field}`);
    }
    const number = typeof value === 'number' ? value : Number(value);
    if (!Number.isSafeInteger(number) || number < 0) throw new Error(`Invalid resource monitor ${field}`);
    return number;
}

function pageNumber(value: unknown, field: string, minimum: number): number {
    const number = nonNegativeInteger(value, field);
    if (number < minimum) throw new Error(`Invalid resource monitor ${field}`);
    return number;
}

function textOrNull(value: unknown): string | null | undefined {
    if (value == null || value === '') return value as null | undefined;
    return typeof value === 'string' ? value : String(value);
}

export function parseResourceMonitorPage(value: unknown): ResourceMonitorPage {
    if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error('Invalid resource monitor response');
    const payload = value as Record<string, unknown>;
    const summaryValue = payload.summary;
    if (!summaryValue || typeof summaryValue !== 'object' || Array.isArray(summaryValue)) throw new Error('Invalid resource monitor summary');
    const summaryRecord = summaryValue as Record<string, unknown>;
    const summary: ResourceMonitorSummary = {
        total: nonNegativeInteger(summaryRecord.total, 'summary.total'),
        normal: nonNegativeInteger(summaryRecord.normal, 'summary.normal'),
        invalid: nonNegativeInteger(summaryRecord.invalid, 'summary.invalid'),
        suspectedInvalid: nonNegativeInteger(summaryRecord.suspectedInvalid, 'summary.suspectedInvalid'),
        unknown: nonNegativeInteger(summaryRecord.unknown, 'summary.unknown'),
    };
    if (!Array.isArray(payload.records)) throw new Error('Invalid resource monitor records');
    const records = payload.records.map((value): ResourceMonitorRecord => {
        if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error('Invalid resource monitor record');
        const record = value as Record<string, unknown>;
        if (record.id == null || (typeof record.id !== 'string' && typeof record.id !== 'number')) throw new Error('Invalid resource monitor record id');
        return {
            id: record.id,
            movieId: record.movieId as number | string | null | undefined,
            movieTitle: textOrNull(record.movieTitle),
            movieCategory: textOrNull(record.movieCategory),
            name: textOrNull(record.name),
            type: textOrNull(record.type),
            provider: textOrNull(record.provider),
            url: textOrNull(record.url),
            linkStatus: normalizeResourceLinkStatus(record.linkStatus),
            status: textOrNull(record.status),
            auditStatus: record.auditStatus as number | string | null | undefined,
            source: textOrNull(record.source),
            sourceRef: textOrNull(record.sourceRef),
            validatedAt: record.validatedAt,
            lastCheckError: textOrNull(record.lastCheckError),
            createdAt: record.createdAt,
            updatedAt: record.updatedAt,
            gyingMovieKey: textOrNull(record.gyingMovieKey),
        };
    });
    const total = nonNegativeInteger(payload.total, 'total');
    const page = pageNumber(payload.page, 'page', 1);
    const size = pageNumber(payload.size, 'size', 1);
    const pages = pageNumber(payload.pages, 'pages', 0);
    const categorizedTotal = summary.normal + summary.invalid + summary.suspectedInvalid + summary.unknown;
    if (categorizedTotal !== summary.total || records.length > size || pages !== Math.ceil(total / size)) {
        throw new Error('Invalid resource monitor pagination');
    }
    return { summary, records, total, page, size, pages };
}

export function resourceMonitorUrl(query: ResourceMonitorQuery): string {
    const params = new URLSearchParams({
        provider: query.provider.trim(),
        keyword: query.keyword.trim(),
        linkStatus: query.linkStatus,
        page: String(query.page),
        size: String(query.size),
    });
    return '/api/admin/monitoring/resources?' + params;
}

export function resourceRepairKeys(records: ResourceMonitorRecord[]): string[] {
    return Array.from(new Set(records.map(record => record.gyingMovieKey?.trim()).filter((key): key is string => Boolean(key)))).slice(0, 100);
}
