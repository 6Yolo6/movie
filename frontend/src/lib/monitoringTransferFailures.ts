export type FailureNumeric = number | string | null | undefined;

export interface TransferFailureFacet {
    key: string;
    count: number;
}

export interface TransferFailureRecord {
    id: string;
    eventId?: string | null;
    kind?: string | null;
    recordId?: string | number | null;
    movieId?: string | number | null;
    movieTitle?: string | null;
    provider?: string | null;
    source?: string | null;
    sourceRef?: string | null;
    origin?: string | null;
    stage?: string | null;
    category?: string | null;
    failureCode?: string | null;
    failureReason?: string | null;
    occurredAt?: unknown;
    observedAt?: unknown;
    capturedStatus?: string | null;
    currentStatus?: string | null;
    discoveryId?: string | number | null;
    resourceLinkId?: string | number | null;
    repairAction?: unknown;
    raw: Record<string, unknown>;
}

export interface TransferFailureSummary {
    total: number;
    [key: string]: number;
}

export interface TransferFailurePage {
    summary: TransferFailureSummary;
    byProvider: TransferFailureFacet[];
    byCategory: TransferFailureFacet[];
    byKind: TransferFailureFacet[];
    byDay: TransferFailureFacet[];
    records: TransferFailureRecord[];
    total: number;
    page: number;
    size: number;
    lastRefreshAt?: unknown;
    refreshIntervalSeconds: number;
    archiveStartedAt?: unknown;
    collectionStatus: string;
    limitations: string[];
    unreadableArchiveRecords: number;
}

export interface TransferFailureQuery {
    provider: string;
    category: string;
    kind: string;
    movieId: string;
    q: string;
    from: string;
    to: string;
    page: number;
    size: number;
}

const ALL = 'all';
const INTEGER_FIELDS = ['total', 'count', 'eventCount', 'failed', 'failureCount', 'records', 'value'];

function object(value: unknown): Record<string, unknown> | null {
    return value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : null;
}

function first(record: Record<string, unknown> | null, ...keys: string[]): unknown {
    if (!record) return undefined;
    for (const key of keys) if (Object.prototype.hasOwnProperty.call(record, key) && record[key] != null) return record[key];
    return undefined;
}

function text(value: unknown): string | null {
    if (value == null || value === '') return null;
    return typeof value === 'string' ? value : typeof value === 'number' && Number.isFinite(value) ? String(value) : null;
}

function nonNegative(value: unknown, fallback = 0): number {
    if (typeof value !== 'number' && typeof value !== 'string') return fallback;
    const parsed = Number(value);
    return Number.isSafeInteger(parsed) && parsed >= 0 ? parsed : fallback;
}

function positive(value: unknown, fallback: number): number {
    const parsed = nonNegative(value, fallback);
    return parsed > 0 ? parsed : fallback;
}

function facetValue(value: unknown, fallback: string): string {
    const record = object(value);
    return text(first(record, 'key', 'name', 'label', 'category', 'provider', 'kind', 'day', 'date', 'value')) ?? fallback;
}

function facetCount(value: unknown): number {
    const record = object(value);
    if (record) return nonNegative(first(record, 'eventCount', 'total', 'count', 'failed', 'failureCount', 'records', 'value'));
    return nonNegative(value);
}

function facets(value: unknown): TransferFailureFacet[] {
    if (Array.isArray(value)) {
        return value.map((entry, index) => ({
            key: facetValue(entry, 'unknown-' + (index + 1)),
            count: facetCount(entry),
        })).filter(entry => entry.key);
    }
    const record = object(value);
    if (!record) return [];
    return Object.entries(record).map(([key, entry]) => ({
        key: key || 'unknown',
        count: facetCount(entry),
    }));
}

function summaryOf(value: unknown, fallbackTotal: number): TransferFailureSummary {
    const record = object(value);
    if (!record) return { total: nonNegative(value, fallbackTotal) };
    const output: TransferFailureSummary = { total: nonNegative(first(record, 'eventCount', 'total', 'count', 'failed', 'failureCount'), fallbackTotal) };
    for (const [key, entry] of Object.entries(record)) {
        if (INTEGER_FIELDS.includes(key) || typeof entry === 'number' || (typeof entry === 'string' && /^-?\d+$/.test(entry))) {
            output[key] = nonNegative(entry);
        }
    }
    return output;
}

function recordId(record: Record<string, unknown>, index: number): string {
    const value = first(record, 'eventId', 'id', 'recordId', 'failureId');
    return text(value) ?? (text(first(record, 'movieId')) ?? 'event') + '-' + (index + 1);
}

function parseRecord(value: unknown, index: number): TransferFailureRecord {
    const record = object(value);
    if (!record) throw new Error('Invalid transfer failure record');
    return {
        id: recordId(record, index),
        eventId: text(first(record, 'eventId', 'event_id')),
        kind: text(first(record, 'kind', 'type')),
        recordId: first(record, 'recordId', 'record_id') as string | number | null | undefined,
        movieId: first(record, 'movieId', 'movie_id') as string | number | null | undefined,
        movieTitle: text(first(record, 'movieTitle', 'movie_title', 'title')),
        provider: text(first(record, 'provider', 'driveProvider', 'drive_provider')),
        source: text(first(record, 'source')),
        sourceRef: text(first(record, 'sourceRef', 'source_ref')),
        origin: text(first(record, 'origin')),
        stage: text(first(record, 'stage')),
        category: text(first(record, 'category', 'failureCategory', 'failure_category')),
        failureCode: text(first(record, 'failureCode', 'failure_code', 'code')),
        failureReason: text(first(record, 'failureReason', 'failure_reason', 'reason', 'errorMessage', 'error_message')),
        occurredAt: first(record, 'occurredAt', 'occurred_at', 'createdAt', 'created_at'),
        observedAt: first(record, 'observedAt', 'observed_at'),
        capturedStatus: text(first(record, 'capturedStatus', 'captured_status')),
        currentStatus: text(first(record, 'currentStatus', 'current_status', 'status')),
        discoveryId: first(record, 'discoveryId', 'discovery_id') as string | number | null | undefined,
        resourceLinkId: first(record, 'resourceLinkId', 'resource_link_id') as string | number | null | undefined,
        repairAction: first(record, 'repairAction', 'repair_action'),
        raw: record,
    };
}

function statusText(value: unknown): string {
    const record = object(value);
    return text(first(record, 'status', 'state', 'phase')) ?? text(value) ?? 'UNKNOWN';
}

export function parseTransferFailurePage(value: unknown): TransferFailurePage {
    const payload = object(value);
    if (!payload || !Array.isArray(payload.records)) throw new Error('Invalid transfer failure response');
    const records = payload.records.map(parseRecord);
    const total = nonNegative(first(payload, 'total'), records.length);
    const page = positive(first(payload, 'page'), 1);
    const size = Math.min(100, positive(first(payload, 'size'), 20));
    const summary = summaryOf(payload.summary, total);
    if (!summary.total && total) summary.total = total;
    return {
        summary,
        byProvider: facets(payload.byProvider ?? payload.by_provider),
        byCategory: facets(payload.byCategory ?? payload.by_category),
        byKind: facets(payload.byKind ?? payload.by_kind),
        byDay: facets(payload.byDay ?? payload.by_day),
        records,
        total,
        page,
        size,
        lastRefreshAt: first(payload, 'lastRefreshAt', 'last_refresh_at'),
        refreshIntervalSeconds: positive(first(payload, 'refreshIntervalSeconds', 'refresh_interval_seconds'), 900),
        archiveStartedAt: first(payload, 'archiveStartedAt', 'archive_started_at'),
        collectionStatus: statusText(first(payload, 'collectionStatus', 'collection_status')),
        limitations: Array.isArray(payload.limitations) ? payload.limitations.filter((item): item is string => typeof item === 'string') : [],
        unreadableArchiveRecords: nonNegative(payload.unreadableArchiveRecords),
    };
}

export function transferFailureUrl(query: TransferFailureQuery): string {
    const params = new URLSearchParams();
    const filters: Array<[string, string, string?]> = [
        ['provider', query.provider.trim(), ALL],
        ['category', query.category.trim(), ALL],
        ['kind', query.kind.trim(), ALL],
        ['movieId', query.movieId.trim()],
        ['q', query.q.trim()],
        ['from', query.from.trim()],
        ['to', query.to.trim()],
    ];
    for (const [key, value, empty] of filters) if (value && value !== empty) params.set(key, value);
    params.set('page', String(Math.min(100000, positive(query.page, 1))));
    params.set('size', String(Math.min(100, positive(query.size, 20))));
    return '/api/admin/monitoring/transfer-failures?' + params;
}

export function transferFailureLabel(value: unknown): string {
    const normalized = text(value)?.trim();
    return normalized ? normalized : 'UNKNOWN';
}

export function transferFailureSourceRef(value: unknown): string {
    const raw = text(value);
    return raw && /^[A-Za-z0-9_.:-]{1,120}$/.test(raw) && !raw.includes('://') ? raw : '—';
}
