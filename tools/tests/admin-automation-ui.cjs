// Local production build with API fixtures. Never submits a publishing or repair request.
const assert = require('node:assert/strict');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const { base, fixture, json, waitFor } = require('./fixtures/browser.cjs');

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
    failureCode: 'QUARK_FILE_PLAN_DESTINATION', title: 'Directory review fixture', eventAt: record.eventAt, retryEligible: false, directoryReview: {
        reason: 'IDENTITY', candidates: ['Movie 2026', 'S02'], visited: 3, depthLimit: 6, directoryLimit: 64,
        complete: true, ai: 'NO_SELECTION',
    } };
const owned = { domain: 'RESOURCE_LINK', recordId: 82, movieId: record.movieId, resourceLinkId: 82,
    status: 'INVALID', source: 'GYING_PUBLISHED', eventAt: record.eventAt, retryEligible: false };
const missing = { ...owned, source: 'GYING', status: 'NORMAL', movieId: discovery.movieId };
const flow = {
    movieId: record.movieId, title: 'Example film', truncated: true,
    actions: [
        { platform: 'GYING', resourceId: 42, provider: 'QUARK', kind: 'SYNC', version: 'v1' },
        { platform: 'WEIBO', targetId: 3, kind: 'BLOCKED', reason: 'CHECK_HISTORY' },
        { platform: 'TIEBA', targetId: 7, targetName: 'Film forum', forum: 'test', resourceId: 42, kind: 'SEND' },
        { platform: 'QQ_CHANNEL', targetId: 8, resourceId: 42, logId: 97, kind: 'RETRY' },
    ],
    events: [record, owned, { ...record, recordId: 30, status: 'POSTED', failureCode: null }, anchor,
        { ...record, recordId: 29, domain: 'QQ_CHANNEL_POST', platform: 'legacy', status: 'PENDING', failureCode: null }],
};
const overview = {
    movies: [{ movieId: record.movieId, title: 'Example film' }, { movieId: discovery.movieId, title: 'Second' }],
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
async function readRecovery(browser) {
    const closed = { ...record, recordId: 37, platform: 'TIEBA', status: 'FAILED', externalUrl: null,
        retryBlockedReason: 'TIEBA_NOT_POSTED', failureCode: null };
    const discarded = { ...closed, recordId: 36, retryBlockedReason: 'TIEBA_DRAFT_DISCARDED' };
    const calls = { overview: 0, flow: 0, detail: 0 };
    const f = await fixture(browser, {
        width: 390, lang: 'zh',
        onApi: async (route, url) => {
            if (url.pathname === '/api/admin/automation/overview') {
                if (++calls.overview === 1) await route.fulfill({ status: 504, contentType: 'text/html', body: 'Gateway timeout' });
                else await json(route, { ...overview, events: [closed, discarded] });
            } else if (url.pathname === '/api/admin/automation/flow') {
                await json(route, { ...flow, movieId: ++calls.flow === 1 ? 'wrong-film' : closed.movieId,
                    actions: [], events: [closed, discarded] });
            } else if (url.pathname === '/api/admin/automation/events/SOCIAL_POST/37') {
                if (++calls.detail === 1) await json(route, { message: 'upstream error' }, 503);
                else await json(route, { record: closed, timeline: [closed, discarded] });
            } else return false;
            return true;
        },
    });
    const { page, t: { automation: a } } = f;
    const retry = title => page.getByRole('alert').filter({ hasText: title }).getByRole('button', { name: a.reloadData }).click();
    try {
        await page.goto(base + '/admin/automation?movieId=' + closed.movieId, { waitUntil: 'domcontentloaded' });
        await retry(a.loadTimeout);
        await retry(a.loadError);
        const channel = page.locator('[data-platform="TIEBA"]');
        await channel.getByText(a.TIEBA_NOT_POSTED, { exact: true }).waitFor();
        assert.equal(await channel.getByText(a.needsReview).count(), 0);
        await page.locator('[data-event="SOCIAL_POST/36"]').getByText(a.TIEBA_DRAFT_DISCARDED).waitFor();
        await page.locator('[data-event="SOCIAL_POST/37"]').getByText(a.TIEBA_NOT_POSTED).click();
        await retry(a.loadUnavailable);
        const detail = page.getByRole('dialog');
        await detail.getByText(a.tiebaClosed, { exact: true }).waitFor();
        assert.equal(await detail.getByText(a.TIEBA_NOT_POSTED, { exact: true }).count(), 2);
        assert.equal(await detail.getByText(a.TIEBA_DRAFT_DISCARDED, { exact: true }).count(), 1);
        assert.equal(await detail.getByText(a.UNKNOWN_REQUIRES_REVIEW).count(), 0);
        assert.deepEqual(calls, { overview: 2, flow: 2, detail: 2 });
        // The site-wide visit counter posts on navigation. Retry must never issue an action.
        assert.deepEqual(f.requests.filter(r => r.method !== 'GET' && r.path !== '/api/monitoring/page-view'), []);
        await f.overflow();
        console.log('PASS targeted retries and closed Tieba history');
    } finally { await f.done(); }
}

async function run(browser, lang, width) {
    let disabled = false;
    const reviewed = { ...flow.actions[2], kind: 'REVIEW_TIEBA', logId: 35, version: 'review1' };
    let sentToForum = false, checkedLink = false, synced = false, syncChecks = 0;
    const one = { platform: 'GYING', kind: 'SYNC_ONCE', resourceId: 85, provider: 'XUNLEI', version: 'v2/mv/selected' };
    const recheck = { ...reviewed, kind: 'CHECK_TIEBA_LINK' };
    const reviewStatus = width < 600 ? 'SHARE_UNAVAILABLE' : 'SHARE_CHECK_FAILED';
    const f = await fixture(browser, {
        width, lang, theme: width < 600 ? 'dark' : 'light',
        onApi: async (route, url) => {
            const reply = data => json(route, { code: 'OK', data });
            if (url.pathname === '/api/admin/automation/overview') {
                await reply(disabled ? { ...overview, health: { enabled: false }, tiebaFollowUp: [
                    { logId: 35, movieId: record.movieId, title: flow.title, status: 'UNKNOWN' },
                ] } : overview);
            } else if (url.pathname === '/api/admin/automation/movies') {
                const query = url.searchParams.get('q');
                await reply(query === '我家有喜' ? [{ movieId: 'tmdb_new+7', title: '我家有喜', year: 2012 }] : []);
            } else if (url.pathname === '/api/admin/automation/health/check') {
                await reply({ ...overview.health, manual: true, enabled: false });
            } else if (url.pathname === '/api/admin/automation/gying-sync/selected-job') {
                assert.equal(route.request().method(), 'GET');
                synced = ++syncChecks === 2;
                await reply({ status: synced ? 'SYNCED' : 'SYNCING' });
            } else if (url.pathname === '/api/admin/automation/action') {
                const command = route.request().postDataJSON();
                if (command.choice.platform === 'GYING') {
                    assert.equal(command.movieId, 'tmdb_new+7');
                    assert.deepEqual(command.choice, one);
                    assert.equal(command.confirmedManualSync, true);
                    assert.equal(command.confirmed, true);
                    assert.equal(synced, false);
                    await reply({ status: 'SYNCING', jobId: 'selected-job' });
                    return true;
                }
                assert.equal(command.movieId, record.movieId);
                assert.equal(command.confirmed, true);
                if (command.choice.platform === 'TIEBA') {
                    if (command.choice.kind === 'CHECK_TIEBA_LINK') {
                        assert.deepEqual(command.choice, recheck);
                        assert.equal(command.confirmedForum, null);
                        checkedLink = true;
                        await reply({ status: 'CHECKED' });
                        return true;
                    }
                    assert.equal(command.confirmedForum, 'test');
                    if (!sentToForum) {
                        assert.deepEqual(command.choice, flow.actions[2]);
                        assert.equal(command.confirmedNotPosted, undefined);
                        sentToForum = true;
                        await reply({ status: 'UNKNOWN' });
                        return true;
                    }
                    assert.deepEqual(command.choice, reviewed);
                    assert.equal(command.confirmedNotPosted, true);
                    await reply({ status: reviewStatus, logId: reviewed.logId });
                    return true;
                }
                assert.deepEqual(command.choice, flow.actions[3]);
                await reply({ status: 'POSTED' });
            } else if (url.pathname === '/api/admin/automation/flow') {
                const movieId = url.searchParams.get('movieId');
                if (movieId === record.movieId) await reply(sentToForum ? {
                    ...flow, actions: flow.actions.map(action => action.platform === 'TIEBA' ? (checkedLink ? reviewed : recheck) : action),
                } : flow);
                else if (movieId === discovery.movieId) await reply({ movieId, events: [discovery, missing],
                    actions: [{ platform: 'GYING', kind: 'BLOCKED', reason: 'SHARED_RESOURCE' }] });
                else await reply({ movieId, title: '我家有喜', events: [{ ...record, movieId, platform: 'TIEBA', status: 'POSTED', failureCode: null }],
                    actions: [one, { platform: 'WEIBO', kind: 'SEND', resourceId: 85, targetId: 3 },
                        { platform: 'TIEBA', kind: 'BLOCKED', reason: 'ALREADY_SENT', targetId: 7 }],
                    gyingReceipt: synced ? { resourceId: 85, provider: 'XUNLEI', verifiedAt: record.eventAt } : {} });
            } else if (url.pathname === '/api/admin/automation/events/RESOURCE_LINK/82') {
                await reply({ record: owned, timeline: [owned, record] });
            } else if (url.pathname === '/api/admin/automation/events/RESOURCE_HUB_TASK/3') {
                await reply({ record: anchor, timeline: [anchor] });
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
    await f.context.addInitScript(() => {
        Object.defineProperty(navigator, 'clipboard', { value: {
            writeText: async value => { window.fixtureClipboard = value; },
        } });
    });
    await page.goto(base + '/admin/automation', { waitUntil: 'domcontentloaded' });
    const nav = page.getByRole('navigation', { name: t.adminNav.title, exact: true });
    const dialog = page.getByRole('dialog');
    await page.getByTestId('admin-console').waitFor();
    if (width < 1120) {
        const shortcuts = page.getByRole('navigation', { name: t.adminNav.shortcuts });
        await shortcuts.getByRole('link', { name: t.qqAutomationMenu }).waitFor();
        await shortcuts.getByRole('button', { name: t.adminNav.all }).click();
    }
    await nav.waitFor();
    assert.equal(await nav.getByRole('link').count(), 11);
    assert.equal(await nav.locator('[aria-current=page]').getAttribute('href'), '/admin/automation');
    if (width < 1120) {
        await page.keyboard.press('Escape');
        await dialog.waitFor({ state: 'hidden' });
    }
    const branch = key => page.locator('[data-platform="' + key + '"]');
    await branch('WEIBO').getByText(a.UNKNOWN, { exact: true }).waitFor();
    await branch('WEIBO').getByText(a.needsReview + ' 1').waitFor();
    await branch('TIEBA').getByText(a.noEvidence, { exact: true }).waitFor();
    assert.ok(await branch('TIEBA').isDisabled());
    await branch('GYING').getByText(a.INVALID, { exact: true }).waitFor();
    assert.ok((await branch('GYING').innerText()).includes(t.qqAutomationStatus.POSTED));
    await branch('QQ_CHANNEL').getByText(a.PENDING, { exact: true }).waitFor();
    await page.getByText(a.flowLimit, { exact: true }).waitFor();
    assert.equal(f.requests.filter(r => r.path.endsWith('/automation/flow')).length, 1);
    await overflow();
    if (process.env.SCREENSHOT_DIR) {
        const file = require('node:path').join(process.env.SCREENSHOT_DIR, 'automation-' + lang + '-' + width + '.png');
        await page.screenshot({ path: file, animations: 'disabled' });
    }
    await branch('GYING').click();
    await page.locator('[data-flow-record="RESOURCE_LINK/82"]').click();
    assert.equal(await dialog.getByRole('link', { name: a.hub }).getAttribute('href'),
        '/admin/resource-hub?review=discoveries&resourceLinkId=82&movieId=tmdb_test_1');
    await page.keyboard.press('Escape');
    await dialog.waitFor({ state: 'hidden' });
    await branch('WEIBO').click();
    assert.equal(await page.locator('[data-flow-record]').count(), 2);
    await branch('WEIBO').click();
    const film = page.getByRole('combobox', { name: a.flowSelect, exact: true });
    await film.fill('unmatched-fixture-input');
    await page.getByText(a.noMatch).waitFor();
    await film.press('Enter');
    assert.equal(f.requests.filter(r => r.path.endsWith('/automation/flow')).length, 1);
    await film.fill('我家有喜');
    await page.locator('.ant-select-item-option-content').filter({ hasText: 'tmdb_new+7' }).click();
    await branch('TIEBA').getByText(t.qqAutomationStatus.POSTED, { exact: true }).waitFor();
    assert.ok(f.requests.some(r => r.path.endsWith('/automation/flow') && r.params.movieId === 'tmdb_new+7'));
    assert.ok(await branch('WEIBO').isDisabled());
    const operation = key => page.locator('[data-channel="' + key + '"] [data-operation]');
    for (const key of ['GYING','WEIBO','TIEBA','QQ_CHANNEL']) {
        assert.ok(await operation(key).isVisible(), 'Missing film action for ' + key);
        assert.equal(await operation(key).isEnabled(), ['GYING','WEIBO'].includes(key));
    }
    await branch('GYING').getByText(a.noEvidence).waitFor();
    await operation('GYING').click();
    await dialog.getByText(a.manualSyncConfirm).waitFor();
    assert.ok(await dialog.getByRole('button', { name: a.confirmAction }).isDisabled());
    await dialog.getByRole('button', { name: lang === 'zh' ? /取\s*消/ : t.cancel }).click();
    await dialog.waitFor({ state: 'hidden' });
    await operation('WEIBO').click();
    assert.ok((await dialog.innerText()).includes('tmdb_new+7'));
    await dialog.getByRole('button', { name: lang === 'zh' ? /取\s*消/ : t.cancel }).click();
    await dialog.waitFor({ state: 'hidden' });
    await overflow();
    await page.getByText(a.QUARK + ' #2', { exact: true }).waitFor();
    await page.getByText(a.invalid + ' 1', { exact: true }).waitFor();
    await page.getByRole('tab', { name: t.qqAutomationSettings, exact: true }).waitFor();
    await page.getByText(t.monitoring.statuses.RESOURCE_SELECTION, { exact: true }).waitFor();
    assert.equal(f.requests.filter(r => r.path.endsWith('/automation/overview')).length, 1);
    await overflow();
    await page.locator('[data-event="RESOURCE_DISCOVERY/71"]').click();
    const review = page.getByRole('dialog');
    await review.getByText(a.aiNO_SELECTION).waitFor();
    await review.getByText('2. S02').waitFor();
    assert.equal(await review.getByRole('link', { name: a.reviewAction }).getAttribute('href'),
        '/admin/resource-hub?review=discoveries&discoveryId=71&movieId=tmdb_7');
    await review.locator('[data-copy-error]').click();
    const copied = await page.evaluate(() => window.fixtureClipboard);
    assert.ok(copied.includes(discovery.failureCode) && copied.includes('tmdb_7') && copied.includes('#71'));
    assert.ok(!copied.includes('example.org'));
    await overflow();
    await review.getByRole('button', { name: a.openFlow }).click();
    await review.waitFor({ state: 'hidden' });
    await page.waitForFunction(() => document.querySelectorAll('[data-platform]:disabled').length === 4);
    assert.ok(await branch('GYING').isDisabled(), 'A sourced GYING link cannot prove publication');
    await page.getByText(a.SHARED_RESOURCE, { exact: true }).waitFor();
    assert.ok(await operation('GYING').isDisabled());
    assert.equal(await page.locator('button[aria-pressed]').count(), 6);
    await page.locator('button[aria-pressed]').filter({ hasText: a.SOCIAL_POST }).click();
    await page.getByText('METADATA_SYNC', { exact: true }).waitFor({ state: 'hidden' });
    // Changing the domain replaces the rows. Let the filtered list settle before
    // opening the status popup, since its position depends on the list height.
    const event = page.locator('[data-event="SOCIAL_POST/31"]');
    await event.waitFor();
    const status = page.getByRole('combobox', { name: a.status, exact: true });
    await status.evaluate(node => node.scrollIntoView({ block: 'center', behavior: 'instant' }));
    await status.click();
    const unknown = page.locator('.ant-select-item-option-content').filter({ hasText: a.UNKNOWN });
    await unknown.hover();
    await unknown.click();
    await waitFor(() => f.requests.some(r => r.params.domain === 'SOCIAL_POST' && r.params.status === 'UNKNOWN'), 'filtered events');
    await event.click();
    await dialog.getByText(a.UNKNOWN_REQUIRES_REVIEW).waitFor();
    await dialog.getByText('METADATA_SYNC', { exact: true }).waitFor();
    assert.equal(await dialog.locator('a[target="_blank"]').getAttribute('href'), record.externalUrl);
    assert.equal(await dialog.locator('.ant-timeline-item').count(), 2);
    await overflow();
    await dialog.getByText('METADATA_SYNC', { exact: true }).click();
    assert.equal(await dialog.getByRole('link', { name: a.hub }).getAttribute('href'),
        '/admin/resource-hub?review=tasks&taskId=3&movieId=tmdb_test_1');
    await page.keyboard.press('Escape');
    await dialog.waitFor({ state: 'hidden' });
    disabled = true;
    await page.getByRole('button', { name: t.refresh }).first().click();
    await page.getByText(a.disabled, { exact: true }).waitFor();
    assert.equal(await page.locator('a[href="/admin/gying-source#health"]').filter({hasText:a.gyingLink}).getAttribute('href'), '/admin/gying-source#health');
    assert.ok(f.requests.filter(r => r.path.startsWith('/api/admin/')).every(r => r.method === 'GET' && r.path.startsWith('/api/admin/automation/')));
    assert.equal(await page.locator('[data-account]').count(), 9);
    await page.getByTestId('account-check').click();
    await page.getByText(a.QUARK + ' #2', { exact: true }).waitFor();
    await page.getByText(a.lastManual, { exact: false }).waitFor();
    if (process.env.SCREENSHOT_DIR) {
        await page.getByTestId('account-check').locator('xpath=ancestor::div[contains(@class,"ant-card-body")][1]').screenshot({
            path: require('node:path').join(process.env.SCREENSHOT_DIR, 'accounts-' + lang + '-' + width + '.png'),
            animations: 'disabled',
        });
    }
    // The account screenshot scrolls to a different panel. Position the selector
    // before opening its portal so the list has room on mobile screens.
    await film.evaluate(node => node.scrollIntoView({ block: 'center', behavior: 'instant' }));
    await film.click();
    await page.locator('.ant-select-item-option-content').filter({ hasText: record.movieId }).click();
    await page.locator('[data-operation="SYNC"]').click();
    await dialog.getByText(a.confirmSync).waitFor();
    await dialog.getByRole('button', { name: lang === 'zh' ? /取\s*消/ : t.cancel }).click();
    await dialog.waitFor({ state: 'hidden' });
    await page.locator('[data-operation="SEND"]').click();
    assert.ok(await dialog.getByRole('button', { name: a.confirmAction }).isDisabled());
    await dialog.getByRole('textbox').fill('wrong');
    assert.ok(await dialog.getByRole('button', { name: a.confirmAction }).isDisabled());
    await dialog.getByRole('textbox').fill('test');
    assert.ok(await dialog.getByRole('button', { name: a.confirmAction }).isEnabled());
    await page.keyboard.press('Escape');
    await dialog.waitFor({ state: 'hidden' });
    assert.ok(!f.requests.some(r => r.path.endsWith('/automation/action')));
    await page.getByRole('button', { name: a.sendTieba, exact: true }).click();
    await dialog.getByRole('textbox').fill('test');
    await dialog.getByRole('button', { name: a.confirmAction }).click();
    await dialog.waitFor({ state: 'hidden' });
    await page.getByRole('button', { name: new RegExp(a.tiebaFollowUp) }).click();
    await page.locator('[data-operation="CHECK_TIEBA_LINK"]').click();
    await dialog.getByText(a.confirmTiebaCheck).waitFor();
    assert.equal(await dialog.getByRole('textbox').count(), 0);
    await dialog.getByRole('button', { name: a.confirmAction }).click();
    await dialog.waitFor({ state: 'hidden' });
    await page.locator('[data-operation="REVIEW_TIEBA"]').click();
    await dialog.getByText(a.confirmTiebaSend).waitFor();
    await dialog.getByRole('textbox').fill('test');
    assert.ok(await dialog.getByRole('button', { name: a.confirmAction }).isDisabled());
    await dialog.getByRole('checkbox').check();
    await dialog.getByRole('textbox').fill('other');
    assert.ok(await dialog.getByRole('button', { name: a.confirmAction }).isDisabled());
    await dialog.getByRole('textbox').fill('test');
    await overflow();
    await dialog.getByRole('button', { name: a.confirmAction }).click();
    await dialog.waitFor({ state: 'hidden' });
    await page.locator('.ant-message-warning').filter({ hasText: a[reviewStatus] }).filter({ hasText: a.tiebaReviewOpen }).waitFor();
    assert.equal(await page.getByText(a.sent, { exact: true }).count(), 0);
    await page.locator('[data-operation="RETRY"]').click();
    await dialog.getByRole('button', { name: a.confirmAction }).click();
    await page.getByText(a.sent).first().waitFor();
    await dialog.waitFor({ state: 'hidden' });
    assert.deepEqual(f.requests.filter(r => r.method !== 'GET' && r.path.startsWith('/api/admin/automation/')).map(r => r.path),
        ['/api/admin/automation/health/check', ...Array(4).fill('/api/admin/automation/action')]);
    await film.fill('我家有喜');
    await page.locator('.ant-select-item-option-content').filter({ hasText: 'tmdb_new+7' }).click();
    await page.locator('[data-operation="SYNC_ONCE"]').click();
    await dialog.getByRole('checkbox').check();
    await dialog.getByRole('button', { name: a.confirmAction }).click();
    await dialog.waitFor({ state: 'hidden' });
    await page.getByText(a.syncProgress).waitFor();
    assert.ok(await operation('GYING').isDisabled());
    await branch('GYING').getByText(a.verifiedSync).waitFor();
    assert.equal(syncChecks, 2);
    assert.ok((await page.locator('[data-gying-receipt]').innerText()).includes('XUNLEI #85'));
    assert.equal(f.requests.filter(r => r.path.endsWith('/automation/action')).length, 5);
    await overflow();
    await f.done();
    console.log('PASS', lang, width);
}
(async () => {
    const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge', headless: true,
        args: ['--no-first-run', '--disable-background-networking'] });
    try {
        await readRecovery(browser);
        for (const lang of ['zh', 'en']) for (const width of [1280, 390]) await run(browser, lang, width);
    } finally {
        await browser.close();
    }
})().catch(error => { console.error(error); process.exitCode = 1; });
