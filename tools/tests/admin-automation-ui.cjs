// Local production build with API fixtures. Never submits a publishing or repair request.
const assert = require('node:assert/strict');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const { base, fixture, json } = require('./fixtures/browser.cjs');

const kinds = ['RESOURCE_HUB_TASK', 'RESOURCE_DISCOVERY', 'RESOURCE_LINK', 'QQ_BOT_SEARCH', 'QQ_CHANNEL_POST', 'SOCIAL_POST'];
const record = {
    domain: 'SOCIAL_POST', recordId: 31, movieId: 'tmdb_test_1', resourceLinkId: 82, targetId: 3,
    title: 'Sample event', platform: 'WEIBO', eventAt: '2026-11-21T12:40:22', status: 'UNKNOWN',
    failureCode: 'OUTCOME_UNKNOWN', retryEligible: false, retryBlockedReason: 'UNKNOWN_REQUIRES_REVIEW',
    externalUrl: 'https://example.org/post',
};
const anchor = {
    domain: 'RESOURCE_HUB_TASK', recordId: 3, taskId: 3, movieId: record.movieId, taskType: 'METADATA_SYNC',
    scheduledAt: '2026-11-21T10:15:00', eventAt: '2026-11-21T10:50:52', status: 'SUCCEEDED', retryEligible: false,
};
const discovery = { domain: 'RESOURCE_DISCOVERY', recordId: 71, status: 'FAILED', provider: 'QUARK', movieId: 'tmdb_7',
    title: 'Directory review fixture', eventAt: record.eventAt, retryEligible: false, directoryReview: {
        reason: 'IDENTITY', candidates: ['Movie 2026', 'S02'], visited: 3, depthLimit: 6, directoryLimit: 64,
        complete: true, ai: 'NO_SELECTION',
    } };
const overview = {
    generatedAt: record.eventAt, events: [record, discovery, anchor, { ...anchor, domain: 'QQ_BOT_SEARCH', status: 'RESOURCE_SELECTION', taskType: undefined, keyword: 'sample' }],
    domains: Object.fromEntries(kinds.map(domain => [domain, 1])),
    statuses: Object.fromEntries(kinds.map(domain => [domain, domain === 'SOCIAL_POST' ? { UNKNOWN: 1 } : { SUCCEEDED: 1 }])),
    health: {
        enabled: true, checkedAt: record.eventAt,
        accounts: [{ key: 'QUARK', accountIndex: 2, status: 'EXPIRED', reason: 'LOGIN_REQUIRED', consecutiveFailures: 1 }],
        gying: { key: 'GYING', status: 'CONFIGURED', reason: 'SOURCE_CONNECTED' },
        lastPublishedCheckAt: anchor.eventAt, lastPublishedCheck: { status: 'CHECKED', checked: 5, valid: 3, invalid: 1, unclear: 1 },
    },
};
async function run(browser, lang, width) {
    let disabled = false;
    const f = await fixture(browser, {
        width, lang, theme: width < 600 ? 'dark' : 'light',
        onApi: async (route, url) => {
            const reply = data => json(route, { code: 'OK', data });
            if (url.pathname === '/api/admin/automation/overview') {
                await reply(disabled ? { ...overview, health: { enabled: false } } : overview);
            } else if (url.pathname === '/api/admin/automation/events/RESOURCE_DISCOVERY/71') {
                await reply({ record: discovery, timeline: [discovery] });
            } else if (url.pathname === '/api/admin/automation/events') {
                await reply([record]);
            } else if (url.pathname === '/api/admin/automation/events/SOCIAL_POST/31') {
                await reply({ record, timeline: [anchor, record] });
            } else return false;
            return true;
        },
    });
    const { page, t, overflow } = f;
    const a = t.automation;
    page.setDefaultTimeout(18000);
    await page.goto(base + '/admin/automation', { waitUntil: 'domcontentloaded' });
    await page.getByText(a.QUARK + ' #2', { exact: true }).waitFor();
    await page.getByText(a.invalid + ' 1', { exact: true }).waitFor();
    await page.getByRole('tab', { name: t.qqAutomationSettings, exact: true }).waitFor();
    await page.getByText(t.monitoring.statuses.RESOURCE_SELECTION, { exact: true }).waitFor();
    assert.equal(f.requests.filter(r => r.path.endsWith('/automation/overview')).length, 1);
    await overflow();
    await page.getByText(discovery.title, { exact: true }).click();
    const review = page.getByRole('dialog');
    await review.getByText(a.aiNO_SELECTION).waitFor();
    await review.getByText('2. S02').waitFor();
    assert.equal(await review.getByRole('link', { name: a.reviewAction }).getAttribute('href'),
        '/admin/resource-hub?review=discoveries&movieId=tmdb_7');
    await overflow();
    await page.keyboard.press('Escape');
    await review.waitFor({ state: 'hidden' });
    assert.equal(await page.locator('button[aria-pressed]').count(), 6);
    await page.locator('button[aria-pressed]').filter({ hasText: a.SOCIAL_POST }).click();
    await page.getByText('METADATA_SYNC', { exact: true }).waitFor({ state: 'hidden' });
    await page.getByRole('combobox', { name: a.status, exact: true }).click();
    await page.locator('.ant-select-item-option-content').filter({ hasText: a.UNKNOWN }).click();
    await page.getByText(record.title, { exact: true }).click();
    const dialog = page.getByRole('dialog');
    await dialog.getByText(a.UNKNOWN_REQUIRES_REVIEW).waitFor();
    await dialog.getByText('METADATA_SYNC', { exact: true }).waitFor();
    assert.equal(await dialog.locator('a[target="_blank"]').getAttribute('href'), record.externalUrl);
    assert.equal(await dialog.locator('.ant-timeline-item').count(), 2);
    assert.ok(f.requests.some(r => r.params.domain === 'SOCIAL_POST' && r.params.status === 'UNKNOWN'));
    await overflow();
    await page.keyboard.press('Escape');
    await dialog.waitFor({ state: 'hidden' });
    disabled = true;
    await page.getByRole('button', { name: t.refresh }).first().click();
    await page.getByText(a.disabled, { exact: true }).waitFor();
    assert.equal(await page.getByRole('link', { name: a.gyingLink }).getAttribute('href'), '/admin/gying-source#health');
    assert.ok(f.requests.filter(r => r.path.startsWith('/api/admin/')).every(r => r.method === 'GET' && r.path.startsWith('/api/admin/automation/')));
    await f.done();
    console.log('PASS', lang, width);
}
(async () => {
    const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge', headless: true,
        args: ['--no-first-run', '--disable-background-networking'] });
    try {
        for (const lang of ['zh', 'en']) for (const width of [1280, 390]) await run(browser, lang, width);
    } finally {
        await browser.close();
    }
})().catch(error => { console.error(error); process.exitCode = 1; });
