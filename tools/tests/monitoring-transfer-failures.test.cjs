const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const ts = require('../../frontend/node_modules/typescript');
const exported = {};
vm.runInNewContext(ts.transpileModule(fs.readFileSync(path.resolve(__dirname, '../../frontend/src/lib/monitoringTransferFailures.ts'), 'utf8'),
    { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText,
    { exports: exported, URLSearchParams, Number, String });
const { parseTransferFailurePage, transferFailureUrl, transferFailureSourceRef } = exported;
const query = () => ({ provider: 'all', category: 'all', kind: 'all', movieId: '', q: '', from: '', to: '', page: 1, size: 20 });
const payload = () => ({ summary: { eventCount: 31, distinctTransferTaskCount: 9, qqEventCount: 3, discoveryEventCount: 11 },
    byProvider: [{ provider: 'QUARK', eventCount: 17 }], byCategory: [{ category: 'DIRECTORY', eventCount: 13 }],
    byKind: [{ kind: 'QQ_SEARCH', eventCount: 3 }], byDay: [{ day: '2026-12-20', eventCount: 7 }],
    records: [{ eventId: 'failure_1', kind: 'QUARK_TASK', recordId: 42, movieId: 'movie_1', failureReason: 'older failure',
        capturedStatus: 'FAILED', currentStatus: 'SUCCEEDED', occurredAt: '2026-12-20T01:02:03', observedAt: '2026-12-20T02:03:04' }],
    total: 31, page: 2, size: 20, refreshIntervalSeconds: 900, collectionStatus: 'OK', limitations: ['evidence only'] });

test('uses exact backend eventCount facets and preserves distinct task counts', () => {
    const result = parseTransferFailurePage(payload());
    assert.equal(result.summary.total, 31); assert.equal(result.summary.distinctTransferTaskCount, 9);
    assert.equal(result.byProvider[0].count, 17); assert.equal(result.byCategory[0].count, 13);
    assert.equal(result.byKind[0].key, 'QQ_SEARCH'); assert.equal(result.byDay[0].key, '2026-12-20');
    assert.equal(result.byDay[0].count, 7);
});
test('retains the historic diagnostic and captured state when the live record succeeded', () => {
    const record = parseTransferFailurePage(payload()).records[0];
    assert.equal(record.failureReason, 'older failure'); assert.equal(record.capturedStatus, 'FAILED');
    assert.equal(record.currentStatus, 'SUCCEEDED'); assert.equal(record.observedAt, '2026-12-20T02:03:04');
});
test('malformed response and malformed rows trigger the normal load failure path', () => {
    for (const value of [null, {}, { records: [null] }, { records: ['bad row'] }]) assert.throws(() => parseTransferFailurePage(value));
});
test('unsupported future classifications and missing optional metadata remain inspectable', () => {
    const value = payload(); value.records = [{ eventId: 'future', category: 'FUTURE_REASON', currentStatus: 'FUTURE_STATE' }];
    const result = parseTransferFailurePage(value);
    assert.equal(result.records[0].category, 'FUTURE_REASON'); assert.equal(result.records[0].currentStatus, 'FUTURE_STATE');
    assert.equal(result.records[0].movieTitle, null);
});
test('does not display infinite or unsafe numeric counters as real totals', () => {
    const value = payload(); value.byProvider = [{ provider: 'QUARK', eventCount: Infinity }];
    value.summary = { eventCount: 31, distinctTransferTaskCount: -5 }; value.size = 10000;
    const result = parseTransferFailurePage(value);
    assert.equal(result.byProvider[0].count, 0); assert.equal(result.summary.distinctTransferTaskCount, 0); assert.equal(result.size, 100);
});
test('filter URLs preserve literal text, record kind and server pagination', () => {
    const value = { ...query(), q: ' a&b% + 原因 ', kind: 'QQ_SEARCH', movieId: 'movie_1', from: '2026-12-19', to: '2026-12-20', page: 4, size: 50 };
    const url = new URL(transferFailureUrl(value), 'http://localhost');
    assert.equal(url.pathname, '/api/admin/monitoring/transfer-failures'); assert.equal(url.searchParams.get('q'), 'a&b% + 原因');
    assert.equal(url.searchParams.get('kind'), 'QQ_SEARCH'); assert.equal(url.searchParams.get('page'), '4');
    assert.equal(url.searchParams.get('size'), '50'); assert.equal(url.searchParams.get('from'), '2026-12-19');
    assert.equal(url.searchParams.has('provider'), false);
});
test('invalid pagination values stay within the backend contract', () => {
    const url = new URL(transferFailureUrl({ ...query(), page: Infinity, size: 10000 }), 'http://localhost');
    assert.equal(url.searchParams.get('page'), '1'); assert.equal(url.searchParams.get('size'), '100');
});
test('source references show safe IDs and suppress full URLs or structured values', () => {
    assert.equal(transferFailureSourceRef('gying_ac_sample'), 'gying_ac_sample');
    assert.equal(transferFailureSourceRef('https://example.test/s/private-code?token=private'), '—');
    assert.equal(transferFailureSourceRef({ token: 'private' }), '—');
});
test('partial collection and unreadable records remain visible as incomplete', () => {
    const result = parseTransferFailurePage({ ...payload(), collectionStatus: 'PARTIAL', unreadableArchiveRecords: 2 });
    assert.equal(result.collectionStatus, 'PARTIAL'); assert.equal(result.unreadableArchiveRecords, 2);
});
test('every static failure-monitoring label exists in both interface languages', () => {
    const source = fs.readFileSync(path.resolve(__dirname, '../../frontend/src/components/admin/MonitoringTransferFailures.tsx'), 'utf8');
    const keys = [...source.matchAll(/['"]monitoring\.transferFailures\.([A-Za-z][A-Za-z0-9_.]*)['"]/g)].map(match => match[1]);
    for (const language of ['zh', 'en']) {
        const labels = JSON.parse(fs.readFileSync(path.resolve(__dirname, '../../frontend/public/locales/' + language + '/common.json'), 'utf8')).monitoring.transferFailures;
        for (const key of keys) assert.ok(key.split('.').reduce((value, part) => value?.[part], labels), language + ': ' + key);
    }
});
