// Loopback only. No real credentials, drive access, repair, or publish requests.
const assert = require('node:assert/strict');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const { base, fixture, json, waitFor, deferred } = require('./fixtures/browser.cjs');

const movieId = 'tmdb_tv+7';
const reason = 'quark-auto-save run failed: GYING_QQ_TRANSFER_ERROR code=QUARK_FILE_PLAN_DESTINATION\n'
    + '转存目标目录校验失败'.repeat(22) + '\nEnd of error';
const failed = { movieId, id: 71, provider: 'QUARK', source: 'TEST', status: 'FAILED', title: 'Example', failureReason: reason };
const recovered = { ...failed, id: 72, status: 'DISCOVERED', failureReason: null };
const task = { movieId, id: 3, status: 'FAILED', taskType: 'METADATA_SYNC', lastError: reason };
const pendingDiscoveryTask = { movieId: 'Yded', id: 19648, status: 'PENDING', taskType: 'RESOURCE_DISCOVERY', source: 'PANSOU', lastError: null };
const link = { movieId, id: 82, name: 'Review resource', linkStatus: 'INVALID', lastCheckError: reason };
const prefix = '/api/admin/resource-hub/';
const saveJobPath = ['discover', 'jobs', 'save-1'].join('/');
const selectedPath = ['discoveries', '91', 'save-selected'].join('/');
const discoveryPath = ['discover', '19648', 'run'].join('/');
const path = '/admin/resource-hub?review=';
const movie = '&movieId=' + encodeURIComponent(movieId);

async function run(browser, lang, width) {
    let discoveryRunCount = 0;
    const requiresReview = lang === 'en';
    const manualSearches = [];
    const saves = [];
    const candidate = { id: 91, taskId: 31, title: 'Feature (2026) 4K', status: 'DISCOVERED', movieId, provider: 'QUARK', source: 'GYING' };
    const previousManual = { ...failed, id: 73, source: 'ADMIN_MANUAL', failureReason: 'Cannot save your own share' };
    const pending = deferred();
    const f = await fixture(browser, {
        width, lang, theme: width < 600 ? 'dark' : 'light',
        onApi: async (route, url) => {
            if (url.pathname === '/api/admin/movies/' + encodeURIComponent(movieId)) {
                await json(route, { id: movieId, titleCn: 'Feature', status: 'ACTIVE', year: 2026 });
                return true;
            }
            if (!url.pathname.startsWith(prefix)) return false;
            const key = url.pathname.slice(prefix.length);
            const q = url.searchParams;
            const result = rows => ({ records: rows, total: rows.length });
            let data;
            if (key === 'overview') data = { config: {}, worker: {}, tmdbConfigured: true };
            else if (key === 'tasks') {
                const rows = q.get('status') === 'PENDING' ? (discoveryRunCount ? [] : [pendingDiscoveryTask]) : [task];
                data = result(q.get('taskId') === '4'
                    ? [{ ...pendingDiscoveryTask, movieId, id: 4, source: 'ADMIN_MANUAL' }] : rows);
            }
            else if (key === discoveryPath && route.request().method() === 'POST') {
                discoveryRunCount++;
                await pending.promise;
                await json(route, { code: 'OK', data: { status: 'SUCCEEDED', discovered: 1, duplicate: 0, transferTasksCreated: 0 } });
                return true;
            }
            else if (key === 'discover' && route.request().method() === 'POST') {
                manualSearches.push(route.request().postDataJSON());
                data = { taskId: 31, jobId: 'job-1', status: 'SUCCEEDED', result: { discovery: { discovered: 1 } } };
            }
            else if (key === selectedPath && route.request().method() === 'POST') {
                saves.push(route.request().postDataJSON());
                data = { taskId: 31, jobId: 'save-1', status: 'RUNNING', result: { discoveryResultId: 91 } };
            }
            else if (key === saveJobPath && route.request().method() === 'GET') {
                data = { taskId: 31, jobId: 'save-1', status: 'SUCCEEDED', result: {
                    discoveryResultId: 91, requiresReview,
                    published: { discoveryResultId: 91, published: 1, updated: 0, failed: 0 },
                } };
            }
            else if (key === 'links/82/review') data = link;
            else if (key === 'cleanup/duplicate-tmdb') {
                const items = q.get('movieId') === 'Yded' ? [{ fromMovieId: 'tmdb_tv_224377', fromTitle: 'Series',
                    toMovieId: 'Yded', toTitle: 'Series alias', fromResources: 0, toResources: 2, category: 'tv',
                    year: 2026, season: 1, evidence: 'NAME_AND_PEOPLE', reviewRequired: true }] : [];
                data = { scanMode: 'FULL_LIBRARY', dryRun: true, mergeEnabled: false, complete: true,
                    scannedMovies: 300, candidates: items.length, conflicts: 0, excludedMovies: 0,
                    page: 1, pageSize: 100, items, movieId: q.get('movieId') };
            }
            else if (key === 'discoveries') {
                let rows = q.has('resourceLinkId') ? [] : [failed, recovered, previousManual];
                if (q.get('taskId') === '31') rows = saves.length ? [] : [candidate,
                    { ...candidate, id: 92, taskId: 30 }, { ...candidate, id: 93, movieId: 'other' },
                    { ...candidate, id: 94, source: 'ADMIN_MANUAL' }];
                if (q.has('discoveryId')) rows = rows.filter(row => String(row.id) === q.get('discoveryId'));
                if (q.has('status')) rows = rows.filter(row => row.status === q.get('status'));
                data = result(rows);
            } else return false;
            await json(route, { code: 'OK', data });
            return true;
        },
    });
    const { page, t, requests } = f;
    await f.context.addInitScript(() => {
        Object.defineProperty(navigator, 'clipboard', {
            value: { writeText: async value => {
                if (window.denyCopy) throw Error('Clipboard access denied');
                window.copiedText = value;
            } },
        });
    });
    const panel = page.locator('[data-hub-review]');
    const open = async params => {
        requests.length = 0;
        await page.goto(base + path + params, { waitUntil: 'domcontentloaded' });
        await page.getByRole('tab', { name: params.startsWith('tasks') ? t.resourceHubTasks : t.resourceHubDiscoveries,
            selected: true, exact: true }).waitFor();
    };
    const queries = key => requests.filter(r => r.path === prefix + key).map(r => r.params);
    const check = async id => {
        await panel.getByText(reason, { exact: true }).waitFor();
        assert.ok((await panel.innerText()).includes('#' + id));
        assert.ok((await panel.innerText()).includes(movieId));
        const box = await panel.boundingBox();
        assert.ok(box.x >= 0 && box.x + box.width <= width + 1, 'Review must fit the viewport');
        await panel.locator('[data-copy-error]').click();
        await page.waitForFunction(expected => window.copiedText === expected, reason);
        assert.deepEqual(requests.filter(r => r.method !== 'GET' && r.path !== '/api/monitoring/page-view').map(r => r.path), []);
        await f.overflow();
    };
    const manual = base + '/admin/resource-hub?tab=manual' + movie;
    await page.goto(manual + '&source=ADMIN_MANUAL&movieId=other', { waitUntil: 'domcontentloaded' });
    await page.getByText(t.filmTools.invalid, { exact: true }).waitFor();
    assert.equal(requests.filter(r => r.path.startsWith('/api/admin/movies/')).length, 0);
    await page.goto(manual, { waitUntil: 'domcontentloaded' });
    const selected = page.locator('[data-film-search]');
    await selected.getByText('Feature (2026)', { exact: true }).waitFor();
    assert.equal(await selected.getByLabel(t.movieId, { exact: true }).inputValue(), movieId);
    assert.equal(await selected.getByLabel(t.movieId, { exact: true }).isEditable(), false);
    assert.equal(await selected.getByRole('link', { name: t.resourceHubScopedFlow }).getAttribute('href'),
        '/admin/automation?movieId=' + encodeURIComponent(movieId));
    assert.deepEqual(requests.filter(r => r.method !== 'GET' && r.path !== '/api/monitoring/page-view'), []);
    assert.deepEqual(manualSearches, []);
    await selected.getByLabel(t.resourceHubKeyword, { exact: true }).waitFor();
    await selected.getByRole('button', { name: t.resourceHubScopedSearch }).click();
    const choose = selected.getByRole('button', { name: t.resourceHubScopedSave });
    await choose.waitFor();
    assert.equal(await choose.count(), 1);
    assert.deepEqual(manualSearches, [{ movieId, maxResults: 10, source: 'AUTO', deferTransfer: true, runNow: true }]);
    assert.deepEqual(queries('discoveries'), [{ page: '1', size: '100', movieId, taskId: '31', status: 'DISCOVERED', sortOrder: 'desc' }]);
    await f.overflow();
    await choose.click();
    const dialog = page.getByRole('dialog');
    await dialog.getByText(t.resourceHubScopedDetails).waitFor();
    await dialog.getByRole('button', { name: lang === 'zh' ? /取\s*消/ : t.cancel }).click();
    await dialog.waitFor({ state: 'hidden' });
    assert.deepEqual(saves, []);
    await choose.click();
    await dialog.getByRole('button', { name: t.resourceHubScopedSave }).click();
    await selected.getByText(t.resourceHubScopedSaving, { exact: true }).waitFor();
    assert.ok(await choose.isDisabled());
    await selected.getByText(requiresReview ? t.resourceHubScopedReview : t.resourceHubScopedSaved, { exact: true }).waitFor();
    if (requiresReview) assert.equal(await selected.getByRole('link', { name: t.filmTools.resources }).getAttribute('href'),
        '/admin/audit?movieId=' + encodeURIComponent(movieId));
    assert.equal(queries(saveJobPath).length, 1);
    assert.deepEqual(saves, [{ movieId, taskId: 31, provider: 'QUARK', confirmed: true }]);
    assert.deepEqual(requests.filter(r => r.method !== 'GET' && r.path !== '/api/monitoring/page-view').map(r => r.path),
        [prefix + 'discover', prefix + selectedPath]);
    await f.overflow();
    for (const [tab, id] of [['discoveries&discoveryId=', 73], ['tasks&taskId=', 4]]) {
        await open(tab + id + movie);
        await panel.getByText(t.resourceManualHelp, { exact: true }).waitFor();
        const row = page.locator('.ant-table-row[data-row-key="' + id + '"]');
        for (const container of [panel, row]) {
            assert.equal(await container.getByRole('link', { name: t.automation.flow, exact: true }).getAttribute('href'),
                '/admin/automation?movieId=' + encodeURIComponent(movieId));
        }
        if (id === 73) assert.ok(await row.getByRole('checkbox').isDisabled());
        for (const name of [t.resourceHubRun, t.resourceHubRetrySharePublish, t.resourceHubScopedSave]) {
            assert.equal(await row.getByRole('button', { name, exact: true }).count(), 0);
        }
        assert.deepEqual(requests.filter(r => r.method !== 'GET' && r.path !== '/api/monitoring/page-view'), []);
        await f.overflow();
    }
    await open('discoveries&discoveryId=71' + movie);
    await check(71);
    assert.deepEqual(queries('discoveries'), [{ page: '1', size: '20', discoveryId: '71', movieId, sortOrder: 'desc' }]);
    assert.deepEqual(queries('tasks'), []);
    assert.equal(await page.getByPlaceholder(t.movieId, { exact: true }).inputValue(), movieId);
    const cell = page.locator('.ant-table-row[data-row-key="71"]').locator('td').filter({ has: page.locator('[data-copy-error]') });
    await page.evaluate(() => { window.copiedText = ''; });
    await cell.locator('[data-copy-error]').click();
    await page.waitForFunction(expected => window.copiedText === expected, reason);
    await page.evaluate(() => { window.denyCopy = true; });
    await cell.locator('[data-copy-error]').click();
    await page.waitForFunction(expected => window.getSelection()?.toString() === expected, reason);
    await cell.getByRole('button', { name: t.collapse, exact: true }).click();
    await cell.getByRole('button', { name: t.expand, exact: true }).click();
    await cell.getByText(reason, { exact: true }).waitFor();
    await panel.getByRole('button', { name: t.resourceHubReviewMovie }).click();
    await waitFor(() => queries('discoveries').length === 2);
    assert.deepEqual(Object.fromEntries(new URL(page.url()).searchParams), { tab: 'discoveries', movieId });
    assert.deepEqual(queries('discoveries')[1], { page: '1', size: '20', movieId, sortOrder: 'desc' });
    await page.locator('.ant-table-row[data-row-key="72"]').waitFor();
    await open('discoveries&discoveryId=72' + movie);
    await panel.getByText(/DISCOVERED/).waitFor();
    assert.equal(await panel.locator('[data-copy-error]').count(), 0);
    assert.equal(queries('discoveries')[0].status, undefined);
    await open('tasks&taskId=3' + movie);
    await check(3);
    assert.deepEqual(queries('tasks'), [{ page: '1', size: '20', movieId, taskId: '3' }]);
    await open('discoveries&resourceLinkId=82' + movie);
    await check(82);
    assert.equal(queries('discoveries')[0].resourceLinkId, '82');
    assert.deepEqual(queries('links/82/review'), [{ movieId }]);
    await open('discoveries&discoveryId=404' + movie);
    await panel.getByText(t.resourceHubReviewMissing, { exact: true }).waitFor();
    assert.equal(queries('discoveries').length, 1);
    await open('discoveries&discoveryId=71&resourceLinkId=82' + movie);
    await panel.getByText(t.resourceHubReviewInvalid, { exact: true }).waitFor();
    assert.deepEqual(queries('discoveries'), []);
    await panel.getByRole('button', { name: t.resourceHubReviewClear }).click();
    await waitFor(() => queries('discoveries').length);
    assert.deepEqual(queries('discoveries')[0], { page: '1', size: '20', sortOrder: 'desc' });
    await open('discoveries' + movie);
    await waitFor(() => queries('discoveries').length);
    assert.deepEqual(queries('discoveries')[0], { page: '1', size: '20', movieId, sortOrder: 'desc', status: 'FAILED' });
    await page.goto(base + '/admin/resource-hub?tab=duplicates&movieId=Yded', { waitUntil: 'domcontentloaded' });
    await page.getByRole('tab', { name: t.resourceHubDuplicates.tab, selected: true, exact: true }).waitFor();
    const filter = page.getByTestId('duplicate-movie-id');
    assert.equal(await filter.inputValue(), 'Yded');
    assert.equal(await page.getByTestId('duplicate-deduplicate').isDisabled(), true);
    assert.deepEqual(queries('cleanup/duplicate-tmdb'), []);
    await filter.press('Enter');
    await page.locator('.ant-table-row[data-row-key="tmdb_tv_224377:Yded"]').waitFor();
    const taskLink = page.getByRole('link', { name: t.resourceHubDuplicates.viewTasks, exact: true });
    await taskLink.waitFor();
    await taskLink.click();
    await page.getByRole('tab', { name: t.resourceHubTasks, selected: true, exact: true }).waitFor();
    await page.locator('.ant-table-row[data-row-key="19648"]').waitFor();
    assert.deepEqual(queries('tasks').at(-1), { page: '1', size: '20', movieId: 'Yded', status: 'PENDING' });
    assert.equal(discoveryRunCount, 0);
    const run = page.locator('.ant-table-row[data-row-key="19648"] button').filter({ hasText: t.resourceHubRun });
    await run.evaluate(button => { button.click(); button.click(); });
    await waitFor(() => discoveryRunCount > 0);
    assert.equal(await run.isDisabled(), true);
    pending.resolve();
    await page.locator('.ant-table-row[data-row-key="19648"]').waitFor({ state: 'hidden' });
    assert.equal(discoveryRunCount, 1);
    assert.deepEqual(queries('cleanup/duplicate-tmdb'), [{ dryRun: 'true', limit: '100', page: '1', movieId: 'Yded' }]);
    await page.goto(base + '/admin/resource-hub?tab=duplicates&movieId=Yded', { waitUntil: 'domcontentloaded' });
    await page.getByRole('tab', { name: t.resourceHubDuplicates.tab, selected: true, exact: true }).waitFor();
    await f.overflow();
    await filter.fill('no-match');
    await page.getByTestId('duplicate-scan').click();
    await page.getByTestId('duplicate-scan-summary').waitFor();
    assert.equal(await page.locator('.ant-table-row[data-row-key="tmdb_tv_224377:Yded"]').count(), 0);
    assert.equal(queries('cleanup/duplicate-tmdb')[1].movieId, 'no-match');
    assert.ok(!requests.some(r => r.path.includes('/duplicates/')));
    await f.done();
    console.log('PASS resource review', lang, width);
}
(async () => {
    const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge', headless: true,
        args: ['--no-first-run', '--disable-background-networking'] });
    try {
        for (const [lang, width] of [['zh', 1280], ['en', 390]]) await run(browser, lang, width);
    } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
