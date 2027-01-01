// Isolated Next build, mock search jobs and an in-memory clipboard.
const assert = require('node:assert/strict');
const path = require('node:path');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const { base, fixture, json, deferred } = require('./fixtures/browser.cjs');

const magnet = digit => 'magnet:?xt=urn:btih:' + digit.repeat(40);
const results = [
    { mode: 'MAGNET', reply: '请选择要搜索的影片：\n1. 电影 样片 (2025)\n2. 电影 样片 (2024)', links: [], current: 0, pages: 0 },
    { mode: 'MAGNET', reply: '当前第 1/2 页', current: 1, pages: 2, links: [
        { name: '样片 4K', type: 'MAGNET', url: magnet('a') },
        { name: 'Mislabeled link', type: 'MAGNET', url: 'http://example.invalid/fake' },
        { name: 'Cloud link', type: 'DISK', url: 'https://example.invalid/disk' },
    ] },
    { mode: 'MAGNET', reply: '当前第 2/2 页', current: 2, pages: 2, links: [
        { name: '样片 1080P', type: 'MAGNET', url: magnet('b') },
    ] },
    { mode: 'DISK', reply: 'Cloud search complete', links: [] },
];

async function check(browser, lang, width, theme) {
    const queries = [];
    const f = await fixture(browser, { lang, width, theme, onApi: async (route, url) => {
        if (url.pathname === '/api/resource-search/query') {
            const index = queries.length;
            queries.push(route.request().postDataJSON());
            await json(route, { jobId: 'job-' + index, mode: results[index]?.mode, status: 'QUEUED' }, 202);
        } else if (url.pathname.startsWith('/api/resource-search/jobs/')) {
            const jobId = url.pathname.split('/').pop();
            await json(route, { jobId, status: 'SUCCEEDED', ...results[Number(jobId.slice(4))] });
        } else return false;
        return true;
    } });
    const { page, t } = f;
    try {
        await page.addInitScript(() => {
            if (!sessionStorage.getItem('resource-search-history:1')) sessionStorage.setItem('resource-search-history:1', JSON.stringify([{
                id: 'old', command: 'older', label: 'older', reply: 'Legacy disk result',
                status: 'done', createdAt: Date.now(), links: [],
            }]));
            Object.defineProperty(navigator, 'clipboard', { value: {
                async writeText(value) { window.copiedMagnet = value; },
            } });
        });
        await page.goto(base + '/resource-search');
        const disk = page.getByRole('radio', { name: t.discovery.DISK, exact: true });
        const magnets = page.getByRole('radio', { name: t.discovery.MAGNET, exact: true });
        const input = page.getByRole('textbox', { name: t.discovery.input, exact: true });
        const legacy = page.getByText('Legacy disk result', { exact: true });
        const latest = page.getByTestId('search-turn').last();
        await legacy.waitFor();
        assert.ok(await disk.isChecked());
        await input.fill('样片');
        await magnets.click();
        await legacy.waitFor({ state: 'hidden' });
        assert.ok(await magnets.isChecked());
        assert.equal(await input.inputValue(), '样片');
        assert.equal(queries.length, 0);
        assert.equal(new URL(page.url()).searchParams.get('mode'), 'magnet');
        await input.press('Enter');
        await latest.locator('[data-command="1"]').click();
        const group = latest.getByTestId('resource-links-magnet');
        await group.waitFor();
        assert.equal(await latest.getByTestId('resource-qr-card').count(), 1);
        assert.equal(await latest.locator('a[href^="http"]').count(), 0);
        assert.equal(await latest.getByRole('group', { name: t.discovery.providers }).count(), 0);
        assert.equal(await latest.locator('[data-command="资源"]').count(), 0);
        assert.equal(await group.locator('a').first().getAttribute('href'), magnet('a'));
        await group.getByRole('button', { name: t.copy, exact: true }).click();
        assert.equal(await page.evaluate(() => window.copiedMagnet), magnet('a'));
        assert.equal(await group.locator('canvas').count(), 0);
        const toggle = group.locator('button[aria-expanded]');
        await toggle.click();
        await group.locator('canvas').waitFor();
        assert.equal(await group.getByText(magnet('a'), { exact: true }).getAttribute('href'), magnet('a'));
        await f.overflow();
        await toggle.click();
        if (process.env.SCREENSHOT_DIR) await page.screenshot({
            path: path.join(process.env.SCREENSHOT_DIR, 'magnet-' + lang + '-' + width + '.png'), animations: 'disabled',
        });
        await latest.locator('[data-command="下一页"]').click();
        await group.locator('a[href="' + magnet('b') + '"]').first().waitFor();
        await disk.click();
        await legacy.waitFor();
        assert.equal(await page.getByTestId('resource-links-magnet').count(), 0);
        assert.deepEqual(queries, [
            { keyword: '样片', mode: 'MAGNET', previousJobId: null },
            { keyword: '1', mode: 'MAGNET', previousJobId: 'job-0' },
            { keyword: '下一页', mode: 'MAGNET', previousJobId: 'job-1' },
        ]);
        assert.equal(await input.inputValue(), '样片');
        await input.fill('云盘查询');
        await input.press('Enter');
        await page.getByText('Cloud search complete', { exact: true }).waitFor();
        assert.equal(queries.length, 4);
        assert.equal(queries[3].keyword, '云盘查询');
        assert.equal(queries[3].mode, 'DISK');
        assert.equal(queries[3].previousJobId, null);
        await magnets.click();
        await group.waitFor();
        assert.ok(await latest.locator('[data-command="上一页"]').isEnabled());
        await page.reload();
        await group.waitFor();
        assert.ok(await magnets.isChecked());
        assert.ok(await latest.locator('[data-command="上一页"]').isDisabled());
        assert.equal(queries.length, 4);
        await page.getByRole('button', { name: t.library.clearChat, exact: true }).click();
        await page.locator('.ant-popconfirm').getByRole('button', { name: t.library.clearChat }).click();
        await group.waitFor({ state: 'hidden' });
        await disk.click();
        await legacy.waitFor();
        await page.getByText('Cloud search complete', { exact: true }).waitFor();
        assert.deepEqual(f.requests.filter(r => r.method !== 'GET' && !r.path.startsWith('/api/monitoring/'))
            .map(r => [r.method, r.path]), queries.map(() => ['POST', '/api/resource-search/query']));
        console.log('PASS', lang, width, 'magnet selection, copy, pagination and disk history isolation');
    } finally { await f.done(); }
}

async function recover(browser, mismatch) {
    const release = deferred();
    const f = await fixture(browser, { width: 320, onApi: async (route, url) => {
        if (url.pathname !== '/api/resource-search/jobs/unfinished') return false;
        await release.promise;
        await json(route, { ...results[1], jobId: 'unfinished', mode: mismatch ? 'DISK' : 'MAGNET', status: 'SUCCEEDED' });
        return true;
    } });
    const { page, t } = f;
    try {
        await page.addInitScript(() => {
            sessionStorage.setItem('resource-search-job:1', 'unfinished');
            sessionStorage.setItem('resource-search-history:1', JSON.stringify([{
                id: 'unfinished', mode: 'MAGNET', command: '样片', label: '样片', status: 'pending',
                reply: '', createdAt: Date.now(), links: [],
            }]));
        });
        await page.goto(base + '/resource-search?q=draft&auto=1');
        const disk = page.getByRole('radio', { name: t.discovery.DISK, exact: true });
        const magnets = page.getByRole('radio', { name: t.discovery.MAGNET, exact: true });
        await magnets.waitFor();
        await page.waitForFunction(() => document.querySelector('input[value="MAGNET"]')?.checked);
        assert.ok(await magnets.isChecked());
        assert.ok(await disk.isDisabled());
        release.resolve();
        if (mismatch) {
            await page.getByText(t.discovery.expired).waitFor();
            assert.equal(await page.getByTestId('resource-qr-card').count(), 0);
        } else {
            await page.getByTestId('resource-links-magnet').waitFor();
            assert.ok(await page.locator('[data-command="下一页"]').isEnabled());
        }
        assert.ok(await disk.isEnabled());
        assert.equal(await page.evaluate(() => sessionStorage.getItem('resource-search-job:1')), null);
        assert.equal(new URL(page.url()).searchParams.has('auto'), false);
        assert.equal(f.requests.filter(r => r.path === '/api/resource-search/query').length, 0);
        await f.overflow();
        console.log('PASS', mismatch ? 'mixed mode reply rejected' : 'magnet job resumed without duplicate query');
    } finally { release.resolve(); await f.done(); }
}

(async () => {
    assert.ok(process.env.WEB_TEST_BUILD_DIR, 'WEB_TEST_BUILD_DIR must point to an isolated production build');
    const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge', headless: true });
    try {
        await check(browser, 'zh', 360, 'dark');
        await check(browser, 'en', 1440, 'light');
        await recover(browser, false);
        await recover(browser, true);
    } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
