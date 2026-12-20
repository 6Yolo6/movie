import assert from 'node:assert/strict';
import test from 'node:test';
import { createRequire } from 'node:module';
import { readFile } from 'node:fs/promises';

const require = createRequire(import.meta.url);
const ts = require('typescript');
const source = await readFile(new URL('../src/lib/monitoringTransferFailures.ts', import.meta.url), 'utf8');
const exported = {};
new Function('exports', 'URLSearchParams', 'URL', ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
}).outputText)(exported, URLSearchParams, URL);

test('parses failure statistics, historical events and current status with unknown values preserved', () => {
    const page = exported.parseTransferFailurePage({
        summary: { total: '123456', failed: 123456 },
        byProvider: [{ provider: 'QUARK', count: '7' }],
        byCategory: { DIRECTORY: 4, NEW_CATEGORY: '3' },
        byDay: [{ day: '2026-12-19', count: '2' }],
        records: [
            {
                eventId: 'evt-1', kind: 'TRANSFER', recordId: 41, movieId: 'movie-41', movieTitle: 'Fixture',
                provider: 'QUARK', source: 'archive', sourceRef: 'https://secret.example/path?token=hidden',
                origin: 'worker', stage: 'VERIFY', category: 'NEW_CATEGORY', failureCode: 'NEW_CODE',
                failureReason: 'A bounded reason', occurredAt: '2026-12-19T12:00:00', currentStatus: 'RECOVERED',
                discoveryId: 8, resourceLinkId: 9, repairAction: { path: '/admin/movies?movieId=movie-41' },
            },
            { movieId: 'movie-42', category: 'UNSEEN', currentStatus: 'FUTURE_STATUS' },
        ],
        total: 123456, page: 6173, size: 20, lastRefreshAt: '2026-12-20T00:00:00',
        refreshIntervalSeconds: 900, archiveStartedAt: '2026-12-18T00:00:00', collectionStatus: 'RUNNING',
    });
    assert.equal(page.summary.total, 123456);
    assert.deepEqual(page.byProvider[0], { key: 'QUARK', count: 7 });
    assert.deepEqual(page.byCategory[1], { key: 'NEW_CATEGORY', count: 3 });
    assert.equal(page.byDay[0].key, '2026-12-19');
    assert.equal(page.records[0].failureCode, 'NEW_CODE');
    assert.equal(page.records[0].currentStatus, 'RECOVERED');
    assert.equal(page.records[1].id, 'movie-42-2');
    assert.equal(page.collectionStatus, 'RUNNING');
    assert.equal(page.refreshIntervalSeconds, 900);
    assert.equal(exported.transferFailureSourceRef(page.records[0].sourceRef), '—');
});

test('builds bounded server-side filters and preserves literal query values', () => {
    const url = new URL(exported.transferFailureUrl({
        provider: 'QUARK', category: 'NEW CATEGORY', kind: 'TRANSFER', movieId: 'm&42',
        q: 'code% + 中文', from: '2026-12-01', to: '2026-12-20', page: 6173, size: 100,
    }), 'http://fixture');
    assert.equal(url.pathname, '/api/admin/monitoring/transfer-failures');
    assert.equal(url.searchParams.get('provider'), 'QUARK');
    assert.equal(url.searchParams.get('category'), 'NEW CATEGORY');
    assert.equal(url.searchParams.get('kind'), 'TRANSFER');
    assert.equal(url.searchParams.get('movieId'), 'm&42');
    assert.equal(url.searchParams.get('q'), 'code% + 中文');
    assert.equal(url.searchParams.get('from'), '2026-12-01');
    assert.equal(url.searchParams.get('to'), '2026-12-20');
    assert.equal(url.searchParams.get('page'), '6173');
    assert.equal(url.searchParams.get('size'), '100');

    const all = new URL(exported.transferFailureUrl({
        provider: 'all', category: 'all', kind: 'all', movieId: '', q: '', from: '', to: '', page: 0, size: 0,
    }), 'http://fixture');
    assert.equal(all.searchParams.has('provider'), false);
    assert.equal(all.searchParams.get('page'), '1');
    assert.equal(all.searchParams.get('size'), '20');
});

test('rejects malformed pages instead of fabricating a successful empty snapshot', () => {
    for (const value of [null, {}, { records: null }, { records: [null] }]) {
        assert.throws(() => exported.parseTransferFailurePage(value));
    }
});
