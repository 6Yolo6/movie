// Run against an isolated frontend; every API request is intercepted.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const { fixture, base, json } = require('./fixtures/browser.cjs');
const records = Array.from({ length: 57 }, (_, index) => ({ eventId: 'fixture_' + (index + 1),
    kind: index % 11 === 0 ? 'QQ_SEARCH' : 'QUARK_TASK', recordId: index + 1, movieId: 'movie_' + (index + 1),
    movieTitle: 'Fixture title ' + (index + 1), provider: index % 11 === 0 ? 'QQ' : 'QUARK', source: 'GYING', sourceRef: 'source_' + (index + 1),
    origin: index % 11 === 0 ? 'QQ_BOT' : 'GYING_WEEKLY_ONE_SHOT', stage: 'SOURCE_SCOPE', category: 'SCOPE',
    failureCode: 'SCOPE_IDENTITY', failureReason: 'Fixture scope rejected ' + (index + 1),
    occurredAt: '2026-12-20T01:02:03', observedAt: '2026-12-20T02:03:04', capturedStatus: 'FAILED',
    currentStatus: index === 0 ? 'SUCCEEDED' : 'FAILED', repairAction: { type: 'DISCOVERY_DETAIL', path: '/admin/resource-hub' } }));
const body = params => {
    let selected = records;
    for (const field of ['kind', 'provider', 'category', 'movieId']) {
        const value = params.get(field); if (value) selected = selected.filter(record => record[field] === value);
    }
    const q = params.get('q'); if (q) selected = selected.filter(record => record.failureReason.includes(q) || record.movieTitle.includes(q));
    const page = Number(params.get('page')) || 1; const size = Number(params.get('size')) || 20;
    return { summary: { eventCount: selected.length, distinctTransferTaskCount: selected.filter(record => record.kind === 'QUARK_TASK').length,
        discoveryEventCount: 0, qqEventCount: selected.filter(record => record.kind === 'QQ_SEARCH').length, hubTaskEventCount: 0 },
        byProvider: [{ provider: 'QUARK', eventCount: 51 }, { provider: 'QQ', eventCount: 6 }],
        byCategory: [{ category: 'SCOPE', eventCount: selected.length }],
        byKind: [{ kind: 'QUARK_TASK', eventCount: 51 }, { kind: 'QQ_SEARCH', eventCount: 6 }],
        byDay: [{ day: '2026-12-20', eventCount: selected.length }], records: selected.slice((page - 1) * size, page * size),
        total: selected.length, page, size, collectionStatus: 'OK', lastRefreshAt: '2026-12-20T02:15:00',
        archiveStartedAt: '2026-12-20T02:00:00', refreshIntervalSeconds: 900, unreadableArchiveRecords: 0 };
};
const onApi = async (route, url) => {
    if (url.pathname === '/api/admin/monitoring/transfer-failures') { await json(route, body(url.searchParams)); return true; }
    return false;
};
const results = [];
const panel = page => page.locator('[data-transfer-failures]');
async function loaded(f) {
    await f.page.goto(base + '/admin/monitoring', { waitUntil: 'domcontentloaded' });
    await panel(f.page).getByRole('heading', { name: f.t.monitoring.transferFailures.title, exact: true }).waitFor();
    await f.page.waitForFunction(() => document.querySelector('[data-transfer-failure-total]')?.textContent.includes('57'));
}
function safeRequests(f) {
    assert.equal(f.requests.some(request => /\/retry|\/repair|\/publish|\/transfers\/run/.test(request.path)), false);
    assert.ok(f.requests.filter(request => request.path.endsWith('/transfer-failures')).every(request => request.method === 'GET'));
}
(async () => {
    const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge', headless: true,
        args: ['--no-first-run', '--disable-background-networking'] });
    try {
        for (const lang of ['zh', 'en']) for (const theme of ['light', 'dark']) for (const width of [390, 1280]) {
            const f = await fixture(browser, { lang, theme, width, onApi }); await loaded(f);
            assert.equal(await panel(f.page).locator('[data-transfer-failure-record]:visible').count(), 20);
            assert.ok((await panel(f.page).innerText()).includes(f.t.monitoring.transferFailures.historyEvent)
                || (await panel(f.page).innerText()).includes(f.t.monitoring.transferFailures.statuses.SUCCEEDED));
            assert.ok((await panel(f.page).innerText()).includes(f.t.monitoring.transferFailures.origins.GYING_WEEKLY_ONE_SHOT));
            assert.ok((await panel(f.page).innerText()).includes('Fixture scope rejected 1'));
            assert.equal((await panel(f.page).innerText()).includes('monitoring.transferFailures.'), false, 'All visible labels must be translated');
            await f.overflow(); safeRequests(f);
            if (process.env.SCREENSHOT_DIR && lang === 'zh' && theme === 'light') {
                fs.mkdirSync(process.env.SCREENSHOT_DIR, { recursive: true });
                await panel(f.page).scrollIntoViewIfNeeded();
                await f.page.screenshot({ path: path.join(process.env.SCREENSHOT_DIR, 'failure-stats-' + width + '.png'), fullPage: false });
            }
            results.push(lang + '/' + theme + '/' + width + ': counters, causes, current state and layout'); await f.done();
        }
        {
            const f = await fixture(browser, { onApi }); await loaded(f);
            await panel(f.page).locator('.ant-pagination-item-3').click();
            await panel(f.page).getByText('Fixture title 41', { exact: true }).first().waitFor();
            assert.equal(await panel(f.page).locator('[data-transfer-failure-record]:visible').count(), 17);
            const input = panel(f.page).getByPlaceholder(f.t.monitoring.transferFailures.filters.query, { exact: true });
            await input.fill('Fixture scope rejected 56'); await input.press('Enter');
            await panel(f.page).getByText('Fixture title 56', { exact: true }).first().waitFor();
            assert.equal(await panel(f.page).locator('[data-transfer-failure-record]:visible').count(), 1);
            assert.ok(f.requests.some(request => request.params.q === 'Fixture scope rejected 56' && request.params.page === '1'));
            safeRequests(f); results.push('last page and server search beyond first page'); await f.done();
        }
        {
            let unavailable = false;
            const f = await fixture(browser, { onApi: async (route, url) => {
                if (unavailable && url.pathname.endsWith('/transfer-failures')) { await json(route, {}, 503); return true; }
                return onApi(route, url);
            } });
            await loaded(f); unavailable = true;
            await panel(f.page).getByRole('button', { name: new RegExp(f.t.monitoring.transferFailures.refresh + '$') }).click();
            await panel(f.page).getByText(f.t.monitoring.transferFailures.loadError, { exact: true }).waitFor();
            assert.equal(await panel(f.page).locator('[data-transfer-failure-record]:visible').count(), 20);
            assert.ok((await panel(f.page).innerText()).includes(f.t.monitoring.transferFailures.stale));
            safeRequests(f); results.push('refresh failure preserves the previous valid snapshot'); await f.done();
        }
        {
            const f = await fixture(browser, { onApi: async (route, url) => {
                if (url.pathname.endsWith('/transfer-failures')) { await json(route, { ...body(url.searchParams), collectionStatus: 'PARTIAL' }); return true; }
                return false;
            } });
            await loaded(f); await panel(f.page).getByText(f.t.monitoring.transferFailures.incomplete, { exact: true }).waitFor();
            safeRequests(f); results.push('partial collection does not appear complete'); await f.done();
        }
        console.log(JSON.stringify({ passed: true, cases: results.length, results, productionWrites: false }));
    } finally { await browser.close(); }
})().catch(error => { console.error(error.stack); process.exitCode = 1; });
