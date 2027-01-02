// Production frontend, isolated responses. No external accounts or mutations.
const assert = require('node:assert/strict');
const path = require('node:path');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const { base, fixture, json, waitFor, deferred, translations } = require('./fixtures/browser.cjs');

const id = 'library+7';
const film = { id, titleCn: '远山来信', category: 'mv', year: 2026, status: 'ACTIVE', genres: ['剧情'] };
const resource = { id: 123, movieId: id, movieTitle: film.titleCn, name: '正片', auditStatus: 1, linkStatus: 'NORMAL', provider: 'QUARK', type: 'DISK' };
const paged = row => ({ records: [row], total: 1, current: 1, size: 20 });
const source = { title: film.titleCn, typeCode: 'mv', mid: 'movie', localMovie: true, localMovieId: id, activeResourceCount: 1 };
const profile = { provider: 'LOCAL', baseUrl: '', model: 'fixture', enabled: true, fallbacks: [] };
const profiles = Object.fromEntries(['directory','chat','research','embedding'].map(role => [role, profile]));
const domains = ['RESOURCE_HUB_TASK', 'RESOURCE_DISCOVERY', 'RESOURCE_LINK', 'QQ_BOT_SEARCH', 'QQ_CHANNEL_POST', 'SOCIAL_POST'];
const fake = {
    '/api/admin/movies': paged(film),
    '/api/admin/movies/library%2B7': film,
    '/api/resources/admin/all': paged({ ...resource, source: 'ADMIN_MANUAL' }),
    '/api/resources/bind-candidates': [],
    '/api/admin/resource-hub/missing-resources': paged({ ...film, title: film.titleCn }),
    '/api/admin/resource-hub/overview': { config: {}, worker: {}, tmdbConfigured: true },
    '/api/admin/resource-hub/tasks': paged({ id: 4, movieId: id, status: 'PENDING', taskType: 'RESOURCE_DISCOVERY' }),
    '/api/admin/automation/overview': { movies: [{ movieId: 'other', title: film.titleCn }], events: [],
        health: { enabled: false, accounts: [] },
        domains: Object.fromEntries(domains.map(key => [key, 0])),
        statuses: Object.fromEntries(domains.map(key => [key, {}])), generatedAt: '2026-12-31T13:00:00Z' },
    '/api/admin/automation/flow': { movieId: id, title: film.titleCn, actions: [], events: [] },
    '/api/admin/gying-source/candidates/recent': [source],
    '/api/admin/gying-source/candidates/trailers': [],
    '/api/admin/gying-source/candidates/catalog': [source],
    '/api/admin/gying-source/account': {},
    '/api/admin/config': [{ configKey: 'resource.search.rate_limit_per_minute', configValue: '5', description: 'Fixture setting' }],
    '/api/admin/users': paged({ id: 41, username: 'Test user', nickname: 'Visitor', role: 'USER', enabled: true }),
    '/api/admin/comments': paged({ id: 42, relateId: id, content: 'Test comment', status: 1 }),
    '/api/admin/resource-reports': paged({ ...resource, resourceName: 'Test report', status: 'PENDING' }),
    '/api/admin/ai-models': { profiles, version: 1, persistent: true, agentSynchronized: true },
};

async function run(browser, width, lang, theme) {
    const delay = deferred();
    const olderMissing = deferred();
    const f = await fixture(browser, { width, lang, theme, ignoreAbort: true, onApi: async (route, url) => {
        if (!(url.pathname in fake)) return false;
        let data = fake[url.pathname];
        if (url.pathname.endsWith('/missing-resources') && url.searchParams.get('keyword') === 'old') {
            await olderMissing.promise;
            data = paged({ id: 'stale', title: 'Older missing film' });
        }
        if (url.pathname.endsWith('/movies') && url.searchParams.get('keyword') === 'old') {
            await delay.promise;
            data = paged({ ...film, id: 'older', titleCn: 'Old row' });
        }
        if (url.pathname.endsWith('/catalog') && url.searchParams.get('page') === '2') data = [];
        await json(route, data);
        return true;
    } });
    const { page, t, requests } = f;
    const go = async name => {
        await page.goto(base + '/admin/' + name, { waitUntil: 'domcontentloaded' });
        await page.locator('[data-admin-page="' + name.split('?')[0] + '"]').waitFor();
    };
    const check = async name => {
        await page.evaluate(() => document.fonts.ready);
        await page.waitForTimeout(160);
        await f.overflow();
        assert.deepEqual(f.errors, [], name);
        if (process.env.SCREENSHOT_DIR) await page.screenshot({ path: path.join(process.env.SCREENSHOT_DIR, name + '-' + width + '.png'), animations: 'disabled' });
        console.log('PASS', lang, width, name);
    };
    const links = page.locator('[data-film-links="library+7"]').first();
    const byHref = dest => links.locator('a[href^="/admin/' + dest + '?"]');
    const main = page.locator('[data-admin-page]');
    try {
        await go('movies');
        await links.waitFor();
        const search = main.getByPlaceholder(t.searchMovieMetadata);
        await search.fill('old'); await search.press('Enter');
        await waitFor(() => requests.some(r => r.params.keyword === 'old'));
        await search.fill('new'); await search.press('Enter');
        await waitFor(() => requests.some(r => r.params.keyword === 'new'));
        await links.waitFor(); delay.resolve();
        await check('movies');
        assert.equal(await page.getByText('Old row').count(), 0);
        if (width < 992) {
            await main.getByRole('button', { name: t.filmTools.more }).click();
            await main.getByText(id, { exact: true }).first().waitFor();
        }
        await byHref('audit').click();
        await main.getByText('正片', { exact: true }).first().waitFor();
        await main.getByText(t.resourceManualSource, { exact: true }).waitFor();
        assert.equal(await main.getByText(t.resourceManualTrusted).count(), 0);
        assert.equal(await byHref('automation').getAttribute('href'), '/admin/automation?movieId=' + encodeURIComponent(id));
        assert.ok(requests.filter(r => r.path.endsWith('/admin/all')).every(r => r.params.movieId === id));
        await check('audit');
        await main.getByRole('button', { name: t.createResource }).click();
        const modal = page.getByRole('dialog');
        await modal.getByText(/library\+7/).first().waitFor();
        await modal.getByText(t.resourceManualHelp, { exact: true }).waitFor();
        await waitFor(() => requests.some(r => r.path.endsWith('/bind-candidates') && r.params.movieId === id));
        if (width < 992) {
            await modal.getByRole('button', { name: lang === 'zh' ? /取\s*消/ : t.cancel }).click();
        } else {
            // The dialog gets keyboard focus after its opening animation.
            await page.locator('[role="dialog"]:focus-within').waitFor();
            await page.keyboard.press('Escape');
        }
        await modal.waitFor({ state: 'hidden' });
        await page.goBack();
        await links.waitFor();
        assert.equal(await search.inputValue(), 'new');
        await byHref('automation').click();
        await links.waitFor();
        await main.locator('[data-platform]').first().waitFor();
        assert.deepEqual(requests.filter(r => r.path.endsWith('/automation/flow')).map(r => r.params.movieId), [id]);
        await check('automation-flow');
        await byHref('resource-hub').click();
        await main.locator('tr[data-row-key="4"]').waitFor();
        assert.equal(requests.find(r => r.path.endsWith('/resource-hub/tasks')).params.movieId, id);
        await main.getByRole('button', { name: t.filmTools.clearTasks }).click();
        await waitFor(() => requests.filter(r => r.path.endsWith('/resource-hub/tasks')).length === 2);
        assert.equal(new URL(page.url()).searchParams.has('movieId'), false);
        await check('hub');
        const task = main.locator('tr[data-row-key="4"]');
        const run = task.getByRole('button', { name: t.resourceHubRun });
        if (width < 992) {
            const rect = await run.boundingBox();
            assert.ok(rect && rect.x >= 0 && rect.x + rect.width <= width, 'Task action reachable without horizontal scrolling');
        }
        await main.getByRole('tab', { name: t.resourceHubMissingResources, exact: true }).click();
        const row = main.locator('tr[data-row-key="library+7"]');
        await row.getByRole('checkbox').check();
        const clearMissing = main.getByRole('button', { name: t.clearSelection });
        await clearMissing.waitFor();
        const missingSearch = main.getByPlaceholder(t.resourceHubMissingSearchPlaceholder);
        await missingSearch.fill('old'); await missingSearch.press('Enter');
        await waitFor(() => requests.some(r => r.path.endsWith('/missing-resources') && r.params.keyword === 'old'));
        await clearMissing.waitFor({ state: 'hidden' });
        await missingSearch.fill('new'); await missingSearch.press('Enter');
        await waitFor(() => requests.some(r => r.path.endsWith('/missing-resources') && r.params.keyword === 'new'));
        await row.waitFor();
        const finished = page.waitForResponse(res => res.url().includes('missing-resources?') && res.url().includes('keyword=old'));
        olderMissing.resolve();
        await finished;
        await check('missing');
        assert.equal(await main.getByText('Older missing film').count(), 0);
        assert.equal(await row.getByRole('checkbox').isChecked(), false);
        if (width < 1120) {
            await page.getByRole('button', { name: t.adminNav.all, exact: true }).click();
        } else await page.keyboard.press('/');
        const find = page.getByRole('searchbox', { name: t.filmTools.search });
        await find.fill(t.gyingSourceCatalogTab);
        await find.press('Enter');
        await main.getByRole('tab', { name: t.gyingSourceCatalogTab, selected: true }).waitFor();
        await links.waitFor();
        await check('source');
        const candidate = main.locator('tr[data-row-key="mv-movie"]');
        await candidate.waitFor();
        assert.equal(await candidate.getByRole('button', { name: t.filmTools.more }).count(), 0);
        const number = main.getByRole('spinbutton', { name: t.filmTools.catalogPage });
        await number.fill('2'); await number.press('Enter');
        await waitFor(() => requests.some(r => r.path.endsWith('/catalog') && r.params.page === '2'));
        assert.equal(await main.getByRole('button', { name: t.gyingSourceIngestCatalogPage }).isDisabled(), true);
        assert.equal(requests.filter(r => r.path.endsWith('/catalog') && r.params.page === '2').length, 1);
        await main.getByRole('tab', { name: t.gyingSourceHealthTab }).click();
        await page.reload();
        await main.getByRole('tab', { name: t.gyingSourceHealthTab, selected: true }).waitFor();
        await check('health');
        for (const [name, text] of [['reports','Test report'], ['comments','Test comment'], ['users','Test user']]) {
            await go(name);
            await main.getByText(text, { exact: true }).first().waitFor();
            await check(name);
        }
        await go('ai-models');
        await main.getByRole('tab', { name: '助手对话' }).click();
        await main.getByRole('link', { name: '测试已保存配置' }).click();
        await page.waitForURL(url => url.hash === '#model-tests' && url.searchParams.get('role') === 'chat');
        await check('models');
        await go('monitoring');
        await main.locator('a[href="#monitoring-logs"]').click();
        await page.waitForURL(url => url.hash === '#monitoring-logs');
        await check('monitoring');
        const configReads = () => requests.filter(r => r.path === '/api/admin/config').length;
        const beforeSettings = configReads();
        await go('settings');
        await main.getByText('resource.search.rate_limit_per_minute', { exact: true }).waitFor();
        await check('settings');
        const initialReads = configReads();
        assert.equal(initialReads - beforeSettings, 1, 'A direct visit loads settings once after restoring the locale');
        const limit = main.getByRole('textbox', { name: 'resource.search.rate_limit_per_minute', exact: true });
        const saveLimit = main.getByRole('button', { name: t.save + ' resource.search.rate_limit_per_minute' });
        await limit.fill('61');
        assert.equal(await limit.getAttribute('aria-invalid'), 'true');
        assert.ok(await saveLimit.isDisabled());
        await limit.fill('8');
        assert.equal(await limit.getAttribute('aria-invalid'), 'false');
        assert.ok(await saveLimit.isEnabled());
        await limit.press('Tab');
        const changed = main.getByRole('button', { name: t.filmTools.pending });
        await changed.click();
        assert.equal(await changed.getAttribute('aria-pressed'), 'true');
        const switchLanguage = page.getByRole('navigation', { name: t.menu, exact: true })
            .getByRole('button', { name: t.switchLanguage });
        await switchLanguage.click();
        await page.waitForFunction(expected => document.documentElement.lang === expected, lang === 'zh' ? 'en' : 'zh-CN');
        assert.equal(await limit.inputValue(), '8');
        await page.getByRole('navigation', { name: translations[lang === 'zh' ? 'en' : 'zh'].menu, exact: true })
            .getByRole('button', { name: translations[lang === 'zh' ? 'en' : 'zh'].switchLanguage }).click();
        await changed.waitFor();
        const dismissed = page.waitForEvent('dialog');
        const refresh = main.getByRole('button', { name: lang === 'zh' ? /刷\s*新/ : t.refresh }).click();
        const confirm = await dismissed;
        assert.equal(confirm.message(), t.filmTools.confirmRefresh);
        await confirm.dismiss();
        await refresh;
        assert.equal(await limit.inputValue(), '8');
        await main.getByRole('button', { name: lang === 'zh' ? /撤\s*销/ : t.filmTools.discard }).click();
        await limit.waitFor({ state: 'hidden' });
        await changed.click();
        assert.equal(await limit.inputValue(), '5');
        assert.equal(configReads(), initialReads, 'Closing the confirmation keeps the draft without refreshing');
        await go('audit?movieId=one&movieId=two');
        await main.getByText(t.filmTools.invalid).waitFor();
        assert.equal(requests.filter(r => r.path.endsWith('/admin/all')).length, 1);
        await page.goto(base + '/admin/resource-hub?tab=manual&source=ADMIN_MANUAL&movieId=' + encodeURIComponent(id),
            { waitUntil: 'commit' });
        await page.waitForURL(base + '/admin/automation?movieId=' + encodeURIComponent(id));
        await main.locator('[data-platform]').first().waitFor();
        assert.equal(requests.filter(r => r.path.endsWith('/automation/flow')).at(-1).params.movieId, id);
        assert.equal(await main.locator('[data-film-search]').count(), 0);
        await check('manual-link-redirect');
        assert.deepEqual(requests.filter(r => r.method !== 'GET' && !r.path.startsWith('/api/monitoring/')), []);
    } finally { delay.resolve(); olderMissing.resolve(); await f.done(); }
}
(async () => {
    const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge', headless: true });
    try {
        for (const size of [[390, 'zh', 'dark'], [1440, 'en', 'light']]) await run(browser, ...size);
    } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
