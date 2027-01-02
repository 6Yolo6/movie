// Offline only: every API request is mocked; external and unrelated dynamic routes are blocked.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const baseURL = process.env.SOCIAL_PUBLISHING_BASE_URL || 'http://127.0.0.1:18083';
const outputDir = process.env.SOCIAL_PUBLISHING_OUTPUT_DIR;
const target = new URL(baseURL);
if (!['127.0.0.1', 'localhost', '[::1]'].includes(target.hostname) || target.username || target.password) {
    throw new Error('SOCIAL_PUBLISHING_BASE_URL must be a credential-free loopback test server');
}
const translations = Object.fromEntries(['en', 'zh'].map(lang => [lang, JSON.parse(fs.readFileSync(
    path.resolve(__dirname, '../../frontend/public/locales/' + lang + '/common.json'), 'utf8'))]));
const json = (route, body, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });
const pageData = records => ({ records, total: records.length, current: 1, size: 20 });
const states = ['PENDING', 'PREPARE_FAILED', 'PREPARING', 'PUBLISHING', 'POSTED', 'UNKNOWN', 'FAILED', 'FUTURE_STATE'];

const sampleFilm = 'fixture+77';
const queued = ['PENDING', 'PREPARE_FAILED', 'PREPARING', 'PUBLISHING'];

function queueFixture(targets, logs, scenario) {
    const weibo = { ...targets[0], id: 3, platform: 'WEIBO', name: 'Weibo fixture' };
    Object.assign(targets[1], { enabled: true });
    targets.push(weibo);
    const samples = scenario.samples || [
        { id: 41, targetId: 1 }, { id: 42, targetId: 2 },
        { id: 43, targetId: 2, status: 'UNKNOWN', needsReview: true },
        { id: 44, targetId: 2, status: 'PUBLISHING' },
        { id: 45, targetId: 2, needsReview: true },
        { id: 46, targetId: 2, postedAt: '2027-01-01' },
    ];
    logs.length = 0;
    for (const sample of samples) {
        const { id, targetId, film = id, status = 'PREPARE_FAILED', needsReview = false, postedAt, resolution, errorMessage } = sample;
        const movieId = 'earlier+' + film, title = 'Earlier film ' + film, resourceId = 100 + id;
        const queue = { logId: id, targetId, movieId, title, resourceId, status, resolution,
            forum: targets[targetId - 1].targetRef, needsReview, discardable: !needsReview && status === 'PREPARE_FAILED',
            version: 'draft-' + id };
        logs.push({ id, targetId, platform: 'TIEBA', title, movieId, resourceLinkId: resourceId, status, queue, postedAt, errorMessage });
    }
}

function queueFlow(movieId, targets, logs, scenario) {
    const actions = targets.map(target => {
        const base = { platform: target.platform, targetId: target.id, targetName: target.name, forum: target.targetRef };
        const row = logs.find(log => log.targetId === target.id && (movieId === sampleFilm ? queued.includes(log.status) : movieId === log.movieId));
        if (!row && scenario.manual) return { ...base, kind: target.platform === 'WEIBO' ? 'SEND_OWNED' : 'SEND',
            resourceId: 82, provider: 'QUARK', version: 'choice-82' };
        if (!row) return { ...base, kind: 'BLOCKED', reason: 'NO_SHARE' };
        if (row.status === 'POSTED') return { ...base, kind: 'BLOCKED', reason: 'ALREADY_SENT' };
        if (row.status === 'FAILED') return { ...base, kind: 'BLOCKED', reason: row.queue.resolution || 'CHECK_HISTORY', queue: row.queue };
        if (movieId === sampleFilm) return { ...base, kind: 'BLOCKED', reason: 'QUEUE_BUSY', queue: row.queue, shareReason: 'NO_SHARE' };
        return { ...base, queue: scenario.stale ? { ...row.queue, version: 'changed' } : row.queue,
            kind: 'RETRY', logId: row.id, resourceId: row.resourceLinkId, provider: 'QUARK', version: 'choice-' + row.id };
    });
    const events = logs.filter(log => log.movieId === movieId).map(log => ({
        domain: 'SOCIAL_POST', recordId: log.id, movieId, targetId: log.targetId, platform: log.platform, status: log.status,
        retryEligible: false, retryBlockedReason: log.queue.resolution, failureCode: null, postedAt: log.postedAt,
    }));
    if (scenario.manual) {
        events.push({ domain: 'RESOURCE_LINK', recordId: 82, movieId, source: 'ADMIN_MANUAL', status: 'NORMAL',
            resourceType: 'DISK', resourceStatus: 'ACTIVE', resourceLinkId: 82, provider: 'QUARK', retryEligible: false });
        actions.push({ platform: 'GYING', kind: 'SYNC_ONCE', resourceId: 82, provider: 'QUARK', version: 'sync-82' });
    }
    return { movieId, title: movieId === sampleFilm ? 'Selected film' : 'Original film', events, actions, truncated: false };
}

async function fixture(browser, { queueScenario, lang = 'en', width = 1440, httpFailure = false, paged = false, tieba = false, secondForum = false, publishOutcome = 'UNKNOWN', skipOverride, loginStatus = 'IDLE', batchResult, legacyQqPaused = true, owned = 'candidate' } = {}) {
    const context = await browser.newContext({ viewport: { width, height: 1000 },
        locale: lang === 'zh' ? 'zh-CN' : 'en-US', serviceWorkers: 'block' });
    const t = translations[lang];
    await context.addInitScript(lang => {
        Object.defineProperty(navigator, 'clipboard', { value: {
            writeText: async value => { window.fixtureCopy = value; },
        } });
        localStorage.setItem('i18nextLng', lang);
        localStorage.setItem('auth-storage', JSON.stringify({ state: {
            token: 'test-only-placeholder', user: { id: 1, username: 'fixture', role: 'ADMIN' },
        }, version: 0 }));
    }, lang);
    const page = await context.newPage(), errors = [], unexpected = [], mutations = [], saved = [], logQueries = [];
    const reads = { overview: 0, logs: 0, tiebaLogin: 0, owned: 0 };
    page.setDefaultTimeout(15000);
    page.on('pageerror', error => errors.push(error.message));
    const targets = [true, false].map((enabled, i) => ({ id: i + 1, platform: 'WEIBO', accountKey: 'fixture',
        name: enabled ? 'Enabled fixture target' : 'Disabled fixture target', enabled, autoPostEnabled: false,
        scheduleTime: '10:00', postsPerRun: 1, postIntervalSeconds: 60, template: '{{title}}' }));
    if (tieba) Object.assign(targets[0], { platform: 'TIEBA', accountKey: 'default', targetRef: '电影', postIntervalSeconds: 3600 });
    if (secondForum) Object.assign(targets[1], { platform: 'TIEBA', accountKey: 'default', targetRef: '网盘资源', autoPostEnabled: true });
    const logs = states.map((status, i) => ({ id: i + 1, platform: 'WEIBO', targetId: 1,
        resourceLinkId: 100 + i, movieId: 'fixture-movie-' + i, title: 'Fixture ' + status, status }));
    logs.push(...[{ id: 9, targetId: 2, status: 'PENDING' }, { id: 10, targetId: 99, status: 'PENDING' },
        { id: 11, targetId: 1, status: '' }].map(row => ({ platform: 'WEIBO', resourceLinkId: row.id + 100,
            movieId: 'fixture-movie-' + row.id, title: 'Fixture protected ' + row.id, ...row })));
    if (tieba) logs[0].platform = 'TIEBA';
    logs[5].title = '长标题与LongUnbrokenFixtureTitle'.repeat(5);
    logs[5].errorMessage = 'UnconfirmedExternalAcknowledgementFixture'.repeat(7);
    if (paged) for (let id = 12; id <= 23; id++) logs.push({ ...logs[5], id, title: 'Page fixture ' + id });
    if (queueScenario) queueFixture(targets, logs, queueScenario);
    await context.route('**/*', async route => {
        const request = route.request(), url = new URL(request.url());
        if (url.origin !== target.origin) return route.abort();
        if (!url.pathname.startsWith('/api/')) {
            if (url.pathname === '/admin/automation' || url.pathname.startsWith('/_next/') ||
                url.pathname.startsWith('/locales/') || url.pathname === '/favicon.ico') return route.continue();
            return route.abort();
        }
        if (url.pathname === '/api/monitoring/page-view' && request.method() === 'POST') return json(route, {});
        if (queueScenario && request.method() === 'GET' && url.pathname === '/api/admin/automation/flow') {
            return json(route, queueFlow(url.searchParams.get('movieId'), targets, logs, queueScenario));
        }
        if (queueScenario && request.method() === 'POST' && url.pathname === '/api/admin/automation/action') {
            mutations.push(url.pathname);
            saved.push(request.postDataJSON());
            return json(route, { code: 'OK', data: { status: publishOutcome } });
        }
        if (tieba && request.method() === 'POST' && url.pathname === '/api/admin/social-publishing/targets/1/confirm-tieba') {
            mutations.push(url.pathname);
            saved.push(request.postDataJSON());
            return json(route, { code: 'OK', data: { status: publishOutcome, targetId: 1 } });
        }
        if (queueScenario && request.method() === 'POST' && url.pathname === '/api/admin/social-publishing/logs/42/discard-tieba-draft') {
            mutations.push(url.pathname);
            saved.push(request.postDataJSON());
            if (queueScenario.conflict) return json(route, { message: 'Draft state changed' }, 409);
            const row = logs.find(log => log.id === 42);
            row.status = row.queue.status = 'FAILED';
            row.queue.discardable = false;
            row.queue.resolution = 'TIEBA_DRAFT_DISCARDED';
            row.errorMessage = '[TIEBA_NOT_POSTED] 管理员放弃未提交的草稿，不再重试。原记录时间 2027-01-01 08:00:00 Failed before publication: fixture';
            return json(route, { code: 'OK', data: { logId: 42, status: 'FAILED' } });
        }
        if (url.pathname === '/api/admin/social-publishing/tieba/login' && request.method() === 'POST') {
            mutations.push(url.pathname);
            return json(route, { code: 'OK', data: { status: 'STARTING' } });
        }
        if (url.pathname === '/api/admin/social-publishing/tieba/login-status' && request.method() === 'GET') {
            const status = ++reads.tiebaLogin === 1 ? 'WAITING' : 'VERIFICATION_REQUIRED';
            return json(route, { code: 'OK', data: { status, verificationImage: status === 'WAITING'
                ? 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a9ioAAAAASUVORK5CYII=' : null } });
        }
        if (url.pathname === '/api/admin/social-publishing/targets/1/weibo-owned-preview' && request.method() === 'GET') {
            reads.owned++;
            const candidate = owned === 'empty' ? null : { resource_link_id: 22, title: 'Fixture owned resource',
                release_year: 2026, provider: 'QUARK', source: owned === 'manual' ? 'ADMIN_MANUAL' : 'GYING_PUBLISHED',
                share_host: 'pan.quark.cn' };
            return json(route, { code: 'OK', data: { candidate, available: candidate ? 2 : 0, queued: owned === 'queued' ? 1 : 0, unknown: 4 } });
        }
        if (url.pathname === '/api/admin/social-publishing/targets/1/weibo-owned/22' && request.method() === 'POST') {
            mutations.push(url.pathname);
            return json(route, { code: 'OK', data: { status: publishOutcome === 'SKIPPED' ? 'POSTED' : publishOutcome, logId: 22 } });
        }
        if (request.method() !== 'GET') {
            if (request.method() === 'POST' && url.pathname === '/api/admin/social-publishing/targets') {
                mutations.push(url.pathname); saved.push(request.postDataJSON());
                const created = { id: 3, ...saved.at(-1) };
                targets.push(created);
                return json(route, { code: 'OK', data: created });
            }
            if (request.method() === 'PUT' && url.pathname === '/api/admin/social-publishing/targets/1') {
                mutations.push(url.pathname); saved.push(request.postDataJSON());
                Object.assign(targets[0], saved.at(-1)); return json(route, targets[0]);
            }
            if (request.method() === 'POST' && (url.pathname === '/api/admin/social-publishing/logs/1/retry' ||
                url.pathname === '/api/admin/social-publishing/publish-next' ||
                url.pathname === '/api/admin/social-publishing/targets/1/publish-next')) {
                mutations.push(url.pathname);
                if (url.pathname.endsWith('/retry')) logs[0].status = 'UNKNOWN';
                if (httpFailure) return json(route, { message: 'Fixture transport failed after submission' }, 502);
                if (url.pathname.endsWith('/retry')) {
                    return json(route, { code: 'OK', data: { ok: false, status: 'UNKNOWN', retryable: false, blocked: true } });
                }
                const batch = url.pathname === '/api/admin/social-publishing/publish-next';
                if (batch && batchResult) return json(route, { code: 'OK', data: batchResult });
                if (publishOutcome !== 'SKIPPED') logs[0].status = publishOutcome;
                const data = publishOutcome === 'SKIPPED'
                    ? { targetId: 1, status: 'SKIPPED', message: 'No unposted resource candidate', ...skipOverride }
                    : { targetId: 1, logId: 1, status: publishOutcome, retryable: publishOutcome === 'PENDING' };
                return json(route, { code: 'OK', data: batch ? { items: [data] } : data });
            }
            unexpected.push(request.method() + ' ' + url.pathname);
            return route.abort();
        }
        if (url.pathname === '/api/admin/automation/overview') return json(route, {
            events: [], domains: { RESOURCE_HUB_TASK: 0, RESOURCE_DISCOVERY: 0, RESOURCE_LINK: 0,
                QQ_BOT_SEARCH: 0, QQ_CHANNEL_POST: 0, SOCIAL_POST: 0 }, statuses: {}, health: { enabled: false },
        });
        if (url.pathname === '/api/admin/social-publishing/overview') {
            reads.overview++;
            return json(route, { targets, posted: 1, failed: 2, pending: 3, postedLast24Hours: 1,
                processing: 2, unknown: logs.filter(row => row.status === 'UNKNOWN').length, legacyQqPaused,
                publisher: { ok: true, tieba: { loginStatus,
                    forums: secondForum ? [{ forum: '电影', ready: false, status: 'DENIED' },
                        { forum: '网盘资源', ready: true, status: 'READY' }] : void 0, status: tieba ? 'READY' : 'DISABLED', ready: tieba, forum: tieba ? '电影' : '' }, qq: { ready: false, accounts: [] }, weibo: { ready: false } } });
        }
        if (url.pathname === '/api/admin/social-publishing/logs') {
            reads.logs++;
            const query = { page: url.searchParams.get('page'), status: url.searchParams.get('status') };
            for (const key of ['platform', 'logId', 'targetId', 'queue']) {
                if (url.searchParams.has(key)) query[key] = url.searchParams.get(key);
            }
            logQueries.push(query);
            const matching = logs.filter(row => (!query.status || row.status === query.status)
                && (!query.platform || query.platform === row.platform) && (!query.logId || query.logId === String(row.id))
                && (!query.targetId || query.targetId === String(row.targetId)) && (!query.queue || queued.includes(row.status)));
            const current = Number(url.searchParams.get('page') || 1);
            return json(route, { records: matching.slice((current - 1) * 20, current * 20), total: matching.length, current, size: 20 });
        }
        if (url.pathname === '/api/admin/qq-automation/gying-push/preview' && request.method() === 'GET')
            return json(route, { enabled: false, ready: true, groups: [{ text: '群预览示例', lastStatus: 'UNKNOWN' }] });
        if (url.pathname === '/api/admin/qq-automation/overview') return json(route, {
            config: { botMinKeywordLength: 2, botRateLimitPerMinute: 6, botMaxResults: 5,
                botBlockedKeywords: '', botTransferCleanupEnabled: false, botTransferCleanupDelayMinutes: 60,
                botDailyRecommendationEnabled: false, botDailyRecommendationTime: '10:00', botDailyRecommendationCount: 1,
                botGyingPushEnabled: false, botDailyRecommendationGroupIds: '11', botDailyRecommendationTemplate: '{{title}}',
                channelAutoPostEnabled: false, channelIntervalMinutes: 60, channelMaxPostsPerRun: 1,
                channelDailyTime: '10:00', channelPostTotal: 1, channelPostIntervalSeconds: 60,
                channelPostTemplate: '{{title}}', channelCandidateLimit: 20, channelGuildId: '', channelMovieId: '', channelTvId: '' },
            botStatusCounts: {}, botRecentStatusCounts: {}, channelStatusCounts: {}, channelRecentStatusCounts: {},
            botSummary: { total: 0, last24Hours: 0, succeeded: 0, successRate: 0, noResult: 0, ambiguous: 0, blocked: 0, failed: 0 },
        });
        if (url.pathname.startsWith('/api/admin/qq-automation/')) return json(route, pageData([]));
        if (url.pathname === '/api/auth/me') return json(route, { id: 1, username: 'fixture', role: 'ADMIN' });
        if (url.pathname.endsWith('/unread-count')) return json(route, { count: 0 });
        if (url.pathname === '/api/movies/hot-searches') return json(route, []);
        return json(route, {});
    });
    async function open() {
        await page.goto(baseURL + '/admin/automation', { waitUntil: 'domcontentloaded' });
        await page.getByText(t.automation.disabled, { exact: true }).waitFor();
        await page.getByRole('tab', { name: t.socialPublishingTab, exact: true }).click();
        await page.getByTestId('social-retry-1').waitFor();
    }
    return { page, t, logs, reads, mutations, saved, logQueries, open, async close() {
        await context.close();
        assert.deepEqual(unexpected, [], 'No unexpected mutations: ' + JSON.stringify(unexpected));
        assert.deepEqual(errors, [], 'No runtime/hydration errors: ' + JSON.stringify(errors));
    } };
}

async function openBlockedFlow(f) {
    await f.page.goto(baseURL + '/admin/automation?movieId=' + encodeURIComponent(sampleFilm), { waitUntil: 'domcontentloaded' });
    await f.page.locator('[data-queue-log="42"]').waitFor();
}

async function queueHistoryCase(browser, width, lang) {
    const f = await fixture(browser, { width, lang, tieba: true, secondForum: true, queueScenario: {} });
    const { page, t } = f, a = t.automation;
    try {
        await openBlockedFlow(f);
        for (const platform of ['TIEBA', 'WEIBO']) {
            const branch = page.locator('[data-channel="' + platform + '"]');
            assert.equal(await branch.getByText(a.NO_SHARE, { exact: true }).count(), 1);
            assert.equal(await branch.locator('a[href*="source=ADMIN_MANUAL"]').count(), 0);
            assert.equal(await branch.getByText(a.noEvidence, { exact: true }).count(), 1);
            assert.ok(!(await branch.innerText()).replace(/\s/g, '').includes('暂无暂无'));
            for (const [label, tab] of [[a.findShares, 'manual'], [a.reviewShares, 'discoveries']]) {
                assert.equal(await branch.getByRole('link', { name: label, exact: true }).getAttribute('href'),
                    '/admin/resource-hub?tab=' + tab + '&movieId=' + encodeURIComponent(sampleFilm));
            }
        }
        for (const id of [41, 42]) {
            const item = page.locator('[data-queue-log="' + id + '"]');
            assert.ok((await item.innerText()).includes('Earlier film ' + id));
            assert.ok((await item.innerText()).includes(a.queuePreparationFailed));
            assert.ok(await item.getByRole('button', { name: a.retryTieba }).isVisible());
            assert.ok(await item.getByRole('button', { name: a.discardTieba }).isVisible());
        }
        assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
        const item = page.locator('[data-queue-log="42"]');
        await item.getByRole('button', { name: a.discardTieba }).click();
        const dialog = page.getByRole('dialog');
        await dialog.getByText(a.discardTiebaHelp).waitFor();
        await dialog.getByText(a.discardTieba + ' · 网盘资源', { exact: true }).waitFor();
        assert.equal(await dialog.getByRole('textbox').count(), 0);
        assert.ok(await dialog.getByRole('button', { name: a.confirmDiscard }).isEnabled());
        await dialog.getByRole('button', { name: t.cancel === '取消' ? /取\s*消/ : t.cancel }).press('Escape');
        await dialog.waitFor({ state: 'hidden' });
        assert.deepEqual(f.mutations, []);
        await item.getByRole('button', { name: a.viewLog }).click();
        const panel = page.getByRole('tabpanel', { name: t.socialPublishingTab });
        const filters = panel.getByTestId('social-log-filters');
        const target = panel.locator('[data-queue-entry="42"]');
        await target.waitFor();
        await filters.locator('[data-log-id="42"]').waitFor();
        await page.waitForFunction(() => {
            const node = document.querySelector('[data-testid="social-log-filters"]');
            const rect = node.getBoundingClientRect();
            return rect.top < innerHeight && rect.bottom > 0;
        });
        assert.deepEqual(f.logQueries.at(-1), { page: '1', status: null, targetId: '2', logId: '42', platform: 'TIEBA' });
        assert.equal(await panel.locator('[data-queue-entry]').count(), 1);
        await filters.getByRole('checkbox', { name: a.queueOnly }).check();
        const live = panel.locator('[data-queue-entry="44"]');
        await live.getByText(a.queueWaiting).waitFor();
        assert.deepEqual(f.logQueries.at(-1), { page: '1', status: null, targetId: '2', platform: 'TIEBA', queue: 'true' });
        assert.equal(await panel.locator('[data-queue-entry="43"]').count(), 0);
        await filters.getByRole('button', { name: t.clearFilters }).click();
        await panel.locator('[data-queue-entry="43"]').getByText(a.queueReview).waitFor();
        for (const id of [43, 44, 45, 46]) {
            const row = panel.locator('[data-queue-entry="' + id + '"]');
            assert.ok(await row.isVisible());
            assert.equal(await row.locator('[data-retry-draft], [data-discard-draft]').count(), 0);
            assert.equal(await row.getByRole('link', { name: a.openTiebaFlow }).getAttribute('href'),
                '/admin/automation?movieId=' + encodeURIComponent('earlier+' + id));
        }
        assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
        await target.getByRole('button', { name: a.discardTieba }).click();
        await dialog.getByText(a.discardTieba + ' · 网盘资源', { exact: true }).waitFor();
        assert.ok((await dialog.innerText()).includes('Earlier film 42'));
        assert.ok((await dialog.innerText()).includes('#42'));
        await dialog.getByRole('button', { name: a.confirmDiscard }).click();
        await page.locator('.ant-message-success').filter({ hasText: a.draftDiscarded }).waitFor();
        await panel.getByText(a.TIEBA_DRAFT_DISCARDED, { exact: true }).waitFor();
        await panel.getByText(a.tiebaClosed, { exact: true }).waitFor();
        assert.equal(await panel.getByText(a.TIEBA_NOT_POSTED, { exact: true }).count(), 0);
        assert.ok(await panel.locator('[data-discard-draft="41"]').isVisible());
        assert.equal(await panel.locator('[data-discard-draft="42"]').count(), 0);
        assert.deepEqual(f.mutations, ['/api/admin/social-publishing/logs/42/discard-tieba-draft']);
        assert.deepEqual(f.saved[0], { targetId: 2, movieId: 'earlier+42', resourceId: 142, version: 'draft-42',
            confirmedForum: '网盘资源', confirmedDiscard: true });
    } finally { await f.close(); }
}

async function manualShareCase(browser, width, lang) {
    const publishOutcome = width < 768 ? 'SHARE_CHECK_FAILED' : 'SHARE_UNAVAILABLE';
    const f = await fixture(browser, { width, lang, tieba: true, secondForum: true, publishOutcome, queueScenario: { samples: [], manual: true } });
    const { page, t } = f, a = t.automation;
    try {
        await page.goto(baseURL + '/admin/automation?movieId=' + encodeURIComponent(sampleFilm), { waitUntil: 'domcontentloaded' });
        for (const [platform, kind, prompt] of [
            ['TIEBA', 'SEND', a.confirmTiebaSend], ['WEIBO', 'SEND_OWNED', a.confirmSend], ['GYING', 'SYNC_ONCE', a.confirmSync],
        ]) {
            const branch = page.locator('[data-channel="' + platform + '"]');
            const action = branch.locator('[data-operation="' + kind + '"]').first();
            await action.waitFor();
            assert.ok((await branch.innerText()).includes(t.resourceManualTrusted));
            assert.equal(await branch.getByText(a.NO_SHARE).count(), 0);
            assert.equal(await branch.locator('a[href*="resource-hub"]').count(), 0);
            await action.click();
            const dialog = page.getByRole('dialog');
            await dialog.getByText(prompt, { exact: true }).waitFor();
            assert.ok((await dialog.innerText()).includes(a.link + ' #82'));
            const confirm = dialog.getByRole('button', { name: a.confirmAction });
            assert.equal(await confirm.isEnabled(), platform !== 'GYING');
            if (platform === 'TIEBA') assert.equal(await dialog.getByRole('textbox').count(), 0);
            await dialog.locator('.ant-modal-footer .ant-btn').first().click();
            await dialog.waitFor({ state: 'hidden' });
        }
        assert.deepEqual(f.mutations, []);
        await page.locator('[data-channel="TIEBA"] [data-target-id="2"] [data-operation="SEND"]').click();
        const dialog = page.getByRole('dialog');
        await dialog.getByText(a.sendTieba + ' · 网盘资源', { exact: true }).waitFor();
        await dialog.getByRole('button', { name: a.confirmAction }).click();
        await dialog.waitFor({ state: 'hidden' });
        const warning = page.locator('.ant-message-warning').filter({ hasText: a[publishOutcome] });
        await warning.waitFor();
        assert.ok(!(await warning.innerText()).includes(a.tiebaReviewOpen));
        assert.deepEqual(f.mutations, ['/api/admin/automation/action']);
        assert.equal(f.saved[0].choice.resourceId, 82);
        assert.equal(f.saved[0].confirmedForum, '网盘资源');
        assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
    } finally { await f.close(); }
}

async function closedHistoryCase(browser, width, lang) {
    const samples = [
        { id: 48, targetId: 2, film: 47, status: 'POSTED', postedAt: '2027-01-01T12:30:00' },
        { id: 47, targetId: 1, status: 'FAILED', resolution: 'TIEBA_NOT_POSTED',
            errorMessage: '[TIEBA_NOT_POSTED] 已人工核实未发出，不再重试。原记录时间 2027-01-01 09:00:00 UNKNOWN' },
        { id: 49, targetId: 1, status: 'FAILED', needsReview: true, errorMessage: 'UNKNOWN' },
    ];
    const f = await fixture(browser, { width, lang, tieba: true, secondForum: true, queueScenario: { samples } });
    const { page, t } = f, a = t.automation;
    try {
        await page.goto(baseURL + '/admin/automation?movieId=earlier%2B47', { waitUntil: 'domcontentloaded' });
        const branch = page.locator('[data-channel="TIEBA"]');
        const item = branch.locator('[data-queue-log="47"]');
        await item.getByText(a.TIEBA_NOT_POSTED).waitFor();
        assert.ok((await item.innerText()).includes(a.tiebaClosed));
        assert.ok((await branch.locator('[data-target-id="2"]').innerText()).includes(a.ALREADY_SENT));
        for (const warning of [a.needsReview, a.CHECK_HISTORY, a.queueReview, a.TIEBA_DRAFT_DISCARDED]) {
            assert.equal(await branch.getByText(warning).count(), 0, warning);
        }
        await branch.locator('[data-platform="TIEBA"]').click();
        await page.locator('[data-flow-record="SOCIAL_POST/47"]').getByText(a.TIEBA_NOT_POSTED).waitFor();
        assert.equal(await page.locator('[data-flow-record]').count(), 2);
        assert.equal(await item.getByRole('button').count(), 1);
        await item.getByRole('button', { name: a.viewLog }).click();
        const panel = page.getByRole('tabpanel', { name: t.socialPublishingTab });
        await panel.getByText(a.TIEBA_NOT_POSTED, { exact: true }).waitFor();
        await panel.getByText(a.tiebaClosed, { exact: true }).waitFor();
        assert.deepEqual(f.logQueries.at(-1), { page: '1', status: null, targetId: '1', logId: '47', platform: 'TIEBA' });
        assert.equal(await panel.getByText(a.queueReview).count(), 0);
        assert.equal(await panel.getByText(a.draftDiscarded).count(), 0);
        assert.equal(await panel.locator('[data-retry-draft], [data-discard-draft], [data-testid="social-retry-47"]').count(), 0);
        await panel.getByTestId('social-log-filters').getByRole('button', { name: t.clearFilters }).click();
        await panel.locator('[data-queue-entry="49"]').getByText(a.queueReview).waitFor();
        assert.deepEqual(f.mutations, []);
    } finally { await f.close(); }
}

async function queueConfirmationCase(browser) {
    const queueScenario = { stale: true, conflict: true };
    const f = await fixture(browser, { width: 390, lang: 'zh', tieba: true, secondForum: true, queueScenario });
    const { page, t } = f, a = t.automation;
    try {
        await openBlockedFlow(f);
        const dialog = page.getByRole('dialog');
        const item = page.locator('[data-queue-log="42"]');
        const retry = item.getByRole('button', { name: a.retryTieba });
        await retry.click();
        await dialog.getByText(a.queueChanged).waitFor();
        assert.ok(await dialog.getByRole('button', { name: a.confirmAction }).isDisabled());
        await dialog.getByRole('button', { name: t.cancel === '取消' ? /取\s*消/ : t.cancel }).press('Escape');
        await dialog.waitFor({ state: 'hidden' });
        assert.deepEqual(f.mutations, []);
        await item.getByRole('button', { name: a.discardTieba }).click();
        await dialog.getByText(a.discardTieba + ' · 网盘资源', { exact: true }).waitFor();
        await dialog.getByRole('button', { name: a.confirmDiscard }).click();
        await page.locator('.ant-message-warning').filter({ hasText: a.discardUnconfirmed }).waitFor();
        assert.equal(await page.locator('.ant-message-success').count(), 0);
        queueScenario.stale = false;
        await retry.click();
        await dialog.getByText(a.confirmTiebaSend).waitFor();
        assert.ok((await dialog.innerText()).includes('Earlier film 42'));
        assert.ok(!(await dialog.innerText()).includes(sampleFilm));
        await dialog.getByText(a.retryTieba + ' · 网盘资源', { exact: true }).waitFor();
        assert.equal(await dialog.getByRole('textbox').count(), 0);
        assert.ok(await dialog.getByRole('button', { name: a.confirmAction }).isEnabled());
        await dialog.getByRole('button', { name: a.confirmAction }).click();
        await dialog.waitFor({ state: 'hidden' });
        await page.locator('.ant-message-warning').filter({ hasText: a.verifyResult }).waitFor();
        assert.deepEqual(f.mutations, ['/api/admin/social-publishing/logs/42/discard-tieba-draft', '/api/admin/automation/action']);
        const attempt = f.saved[1];
        assert.equal(attempt.movieId, 'earlier+42');
        assert.equal(attempt.confirmed, true);
        assert.equal(attempt.confirmedForum, '网盘资源');
        assert.equal(attempt.choice.logId, 42);
        assert.equal(attempt.choice.targetId, 2);
        assert.equal(attempt.choice.queue.version, 'draft-42');
        assert.equal(attempt.choice.version, 'choice-42');
        assert.equal(new URL(page.url()).searchParams.get('movieId'), sampleFilm);
    } finally { await f.close(); }
}

async function main() {
    const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge', headless: true });
    const results = [];
    async function run(name, scenario) {
        await scenario(); results.push({ name, status: 'passed' }); console.log('PASS ' + name);
    }
    try {
        for (const [width, lang] of [[390, 'zh'], [1440, 'en']]) {
            await run('Direct admin share with individual confirmations ' + width, () => manualShareCase(browser, width, lang));
            await run('Tieba blocked film, scoped history and discard ' + width, () => queueHistoryCase(browser, width, lang));
            await run('Tieba confirmed absence and independent forum receipt ' + width, () => closedHistoryCase(browser, width, lang));
        }
        await run('Tieba review excludes stale drafts and confirms the exact original film', () => queueConfirmationCase(browser));
        for (const [width, lang] of [[390, 'zh'], [1440, 'en']]) await run('Per-forum access and read-only GYING group preview ' + width, async () => {
            const f = await fixture(browser, { width, lang, tieba: true, secondForum: true });
            try {
                await f.open();
                const toggle = f.page.getByRole('switch', { name: f.t.socialPublishingTiebaToggle, exact: true }).nth(1);
                assert.ok(await toggle.isEnabled());
                assert.equal(await toggle.getAttribute('aria-checked'), 'false');
                await toggle.click();
                assert.equal(await toggle.getAttribute('aria-checked'), 'true');
                await f.page.getByRole('tab', { name: f.t.qqAutomationSettings, exact: true }).click();
                await f.page.getByRole('button', { name: f.t.gyingPush.preview }).click();
                await f.page.getByText('群预览示例').waitFor();
                assert.ok(await f.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
                if (outputDir) {
                    fs.mkdirSync(outputDir, { recursive: true });
                    await f.page.screenshot({ path: path.join(outputDir, 'gying-preview-' + width + '.png'), animations: 'disabled' });
                }
                await f.page.getByText(f.t.gyingPush.UNKNOWN, { exact: true }).waitFor();
                await f.page.keyboard.press('Escape');
                await f.page.getByRole('switch', { name: f.t.gyingPush.title, exact: true }).click();
                const settings = f.page.locator('form').filter({ has: f.page.getByRole('switch', { name: f.t.gyingPush.title }) });
                await settings.locator('button[type="submit"]').click();
                const notice = f.page.getByText(f.t.gyingPush.confirmNote, { exact: true });
                await notice.waitFor();
                await f.page.keyboard.press('Escape');
                await notice.waitFor({ state: 'hidden' });
                assert.deepEqual(f.mutations, []);
            } finally { await f.close(); }
        });

        for (const width of [390, 1440]) await run('Tieba explicit confirmation and share check at ' + width, async () => {
            const publishOutcome = width < 768 ? 'SHARE_UNAVAILABLE' : 'SHARE_CHECK_FAILED';
            const f = await fixture(browser, { width, lang: width < 768 ? 'zh' : 'en', tieba: true, publishOutcome });
            try {
                await f.open();
                await f.page.getByText(f.t.socialPublishingTiebaHelp, { exact: true }).waitFor();
                assert.equal(await f.page.getByText(f.t.socialPublishingLegacyGuard, { exact: true }).count(), 0, 'paused legacy QQ hides the migration warning');
                assert.equal(await f.page.getByTestId('social-retry-1').isEnabled(), false);
                const targetRow = width < 768 ? f.page.getByTestId('social-target-mobile-1')
                    : f.page.getByRole('row').filter({ has: f.page.getByRole('switch', { name: f.t.socialPublishingTiebaToggle, exact: true }) });
                const publish = targetRow.getByRole('button', { name: f.t.socialPublishingPublish });
                const title = f.t.socialPublishingTiebaConfirm.replace('{{forum}}', '电影');
                const dialog = f.page.getByRole('dialog', { name: title, exact: true });
                const confirm = dialog.getByRole('button', { name: f.t.socialPublishingPublish, exact: true });
                await publish.click();
                await dialog.locator('.ant-modal-confirm-title').filter({ hasText: title }).waitFor();
                await dialog.getByText(f.t.automation.confirmTiebaSend, { exact: true }).waitFor();
                await confirm.press('Escape');
                await dialog.waitFor({ state: 'hidden' });
                assert.deepEqual(f.mutations, []);
                await publish.click();
                await confirm.click();
                await dialog.waitFor({ state: 'hidden' });
                await f.page.getByTestId('social-publish-result').filter({ hasText: f.t.automation[publishOutcome] }).waitFor();
                assert.equal(await f.page.locator('.ant-message-success').count(), 0);
                assert.deepEqual(f.mutations, ['/api/admin/social-publishing/targets/1/confirm-tieba']);
                assert.deepEqual(f.saved[0], { confirmedForum: '电影' });
            } finally { await f.close(); }
        });
        for (const width of [390, 1440]) await run('Weibo owned preview and exact confirmation at ' + width, async () => {
            const f = await fixture(browser, { width, lang: width === 390 ? 'zh' : 'en', owned: 'manual' });
            try {
                await f.open();
                const preview = f.page.getByTestId('weibo-owned-preview-1');
                const dialog = f.page.getByRole('dialog', { name: f.t.socialPublishingOwnedWeiboPreviewTitle });
                await preview.click();
                await dialog.getByText('Fixture owned resource').waitFor();
                assert.equal(await dialog.getByText('pan.quark.cn', { exact: false }).count(), 1);
                assert.ok((await dialog.innerText()).includes(f.t.resourceManualSource));
                await dialog.locator('.ant-modal-footer .ant-btn').first().click();
                assert.deepEqual(f.mutations, []);
                await preview.click();
                await dialog.getByText('Fixture owned resource').waitFor();
                await dialog.getByRole('button', { name: f.t.socialPublishingOwnedWeiboPublish, exact: true }).click();
                await f.page.getByTestId('social-publish-result').filter({ hasText: f.t.socialPublishingUnknownExplain.replace('{{logId}}', '22') }).waitFor();
                assert.deepEqual(f.mutations, ['/api/admin/social-publishing/targets/1/weibo-owned/22']);
                assert.equal(f.reads.owned, 2);
                assert.equal(await f.page.locator('.ant-message-success').count(), 0);
            } finally { await f.close(); }
        });
        for (const owned of ['empty', 'queued']) await run('Weibo owned confirmation disabled for ' + owned, async () => {
            const f = await fixture(browser, { owned });
            try {
                await f.open();
                await f.page.getByTestId('weibo-owned-preview-1').click();
                const dialog = f.page.getByRole('dialog', { name: f.t.socialPublishingOwnedWeiboPreviewTitle });
                await dialog.getByText(owned === 'empty' ? f.t.socialPublishingNoCandidate : 'Fixture owned resource').waitFor();
                assert.equal(await dialog.getByRole('button', { name: f.t.socialPublishingOwnedWeiboPublish }).isEnabled(), false);
                assert.deepEqual(f.mutations, []);
            } finally { await f.close(); }
        });
        await run('Tieba account confirmation is visible with posting off', async () => {
            const f = await fixture(browser, { lang: 'zh', loginStatus: 'AUTHORIZED' });
            try {
                await f.open();
                await f.page.getByTestId('tieba-login-summary').filter({ hasText: f.t.socialPublishingTiebaLoginState.AUTHORIZED }).waitFor();
                await f.page.getByText(f.t.socialPublishingTiebaLoginUnavailable, { exact: true }).waitFor();
                assert.deepEqual(f.mutations, []);
            } finally { await f.close(); }
        });
        await run('Tieba QR polls from startup through manual verification with publishing disabled', async () => {
            const f = await fixture(browser, { width: 390, lang: 'zh' });
            try {
                await f.open();
                await f.page.getByText(f.t.socialPublishingTiebaLogin, { exact: true }).click();
                const dialog = f.page.getByRole('dialog', { name: f.t.socialPublishingTiebaLoginTitle });
                await dialog.getByAltText(f.t.socialPublishingTiebaQrAlt).waitFor();
                await dialog.getByText(f.t.socialPublishingTiebaVerificationHelp).waitFor();
                assert.equal(await dialog.getByAltText(f.t.socialPublishingTiebaQrAlt).count(), 0);
                assert.deepEqual(f.mutations, ['/api/admin/social-publishing/tieba/login']);
            } finally { await f.close(); }
        });
        await run('unpaused legacy QQ still blocks new QQ publishing', async () => {
            const f = await fixture(browser, { lang: 'zh', width: 430, legacyQqPaused: false });
            try {
                await f.open();
                await f.page.getByText(f.t.socialPublishingLegacyGuard, { exact: true }).waitFor();
            } finally { await f.close(); }
        });
        await run('Tieba login gap is explicit while disabled', async () => {
            const f = await fixture(browser, { lang: 'zh', width: 430 });
            try {
                await f.open();
                await f.page.getByText(f.t.socialPublishingTiebaLoginUnavailable, { exact: true }).waitFor();
                assert.deepEqual(f.mutations, []);
            } finally { await f.close(); }
        });
        for (const tieba of [false, true]) await run('Tieba draft can save with publishing unavailable or forum mismatch ' + tieba, async () => {
            const f = await fixture(browser, { lang: 'zh', tieba });
            try {
                await f.open();
                await f.page.getByText(f.t.socialPublishingAddTarget, { exact: true }).last().click();
                const dialog = f.page.getByRole('dialog', { name: f.t.socialPublishingAddTarget, exact: true });
                await dialog.getByTestId('social-create-platform').click();
                const option = f.page.locator('.ant-select-dropdown:visible .ant-select-item-option').filter({ hasText: f.t.automation.TIEBA });
                await option.click();
                const forumField = dialog.getByRole('textbox', { name: f.t.socialPublishingTiebaForum });
                await forumField.waitFor();
                const enable = dialog.getByRole('switch', { name: f.t.socialPublishingTiebaToggle, exact: true });
                if (tieba) {
                    assert.ok(await enable.isEnabled());
                    await enable.click();
                }
                await dialog.locator('input:not([readonly])').nth(0).fill('贴吧测试草稿');
                await forumField.fill('另一个论坛');
                const reason = tieba ? f.t.socialPublishingTiebaNotListed : f.t.socialPublishingTiebaEnableUnavailable;
                await dialog.getByText(reason, { exact: true }).waitFor();
                assert.ok(await enable.isDisabled());
                assert.equal(await enable.getAttribute('aria-checked'), 'false');
                await dialog.getByRole('switch', { name: f.t.socialPublishingAutoPost, exact: true }).click();
                await dialog.getByRole('textbox', { name: f.t.socialPublishingTime, exact: true }).fill('09:35');
                await dialog.locator('.ant-modal-footer .ant-btn-primary').click();
                await dialog.waitFor({ state: 'hidden' });
                assert.deepEqual(f.mutations, ['/api/admin/social-publishing/targets']);
                assert.deepEqual([f.saved[0].platform, f.saved[0].targetRef, f.saved[0].enabled], ['TIEBA', '另一个论坛', false]);
                assert.equal(f.saved[0].autoPostEnabled, true);
                assert.equal(f.saved[0].scheduleTime, '09:35');
                assert.equal(f.saved[0].postsPerRun, 3);
                assert.equal(f.saved[0].postIntervalSeconds, 3600);
            } finally { await f.close(); }
        });
        for (const width of [390, 1440]) await run('Tieba scheduled publishing settings are available ' + width, async () => {
            const f = await fixture(browser, { lang: width < 768 ? 'zh' : 'en', width, tieba: true });
            try {
                await f.open();
                await f.page.getByText(f.t.socialPublishingSelectionPolicy, { exact: true }).waitFor();
                const targetRow = width < 768 ? f.page.getByTestId('social-target-mobile-1')
                    : f.page.getByRole('switch', { name: f.t.socialPublishingTiebaToggle }).locator('xpath=ancestor::tr');
                const enabled = targetRow.getByRole('switch', { name: f.t.socialPublishingTiebaToggle, exact: true });
                assert.equal(await enabled.isEnabled(), true);
                const auto = targetRow.getByRole('switch', { name: f.t.socialPublishingAutoPost, exact: true });
                const time = targetRow.getByRole('textbox', { name: f.t.socialPublishingTime, exact: true });
                await enabled.click();
                assert.equal(await enabled.getAttribute('aria-checked'), 'false');
                await enabled.click();
                const count = targetRow.getByRole('spinbutton', { name: f.t.socialPublishingPosts });
                assert.equal(await count.isEnabled(), true);
                assert.equal(await count.getAttribute('aria-valuemax'), '3');
                await count.fill('3');
                assert.equal(await targetRow.getByRole('spinbutton', { name: f.t.socialPublishingInterval }).isDisabled(), true);
                await auto.click();
                await time.fill('08:30');
                const saveResponse = f.page.waitForResponse(response => response.url().includes('/api/admin/social-publishing/targets/1') && response.request().method() === 'PUT');
                if (width < 768) await f.page.getByTestId('social-target-save-1').click();
                else await targetRow.getByRole('button', { name: f.t.save, exact: true }).click();
                await saveResponse;
                assert.deepEqual(f.mutations, ['/api/admin/social-publishing/targets/1']);
                assert.equal(f.saved[0].platform, 'TIEBA');
                assert.equal(f.saved[0].enabled, true);
                assert.equal(f.saved[0].autoPostEnabled, true);
                assert.equal(f.saved[0].scheduleTime, '08:30');
                assert.equal(f.saved[0].postsPerRun, 3);
                assert.equal(f.saved[0].postIntervalSeconds, 3600);
            } finally { await f.close(); }
        });
        for (const settings of [{ lang: 'zh', width: 1440 }, { lang: 'en', width: 1440 }, { lang: 'zh', width: 360 }, { lang: 'en', width: 360 }, { lang: 'zh', width: 390 }, { lang: 'zh', width: 430 }]) {
            await run('status protection ' + settings.lang + '-' + settings.width, async () => {
                const f = await fixture(browser, settings);
                try {
                    await f.open();
                    assert.equal(await f.page.locator('html').getAttribute('lang'), settings.lang === 'zh' ? 'zh-CN' : 'en');
                    for (let id = 1; id <= 11; id++) {
                        const button = f.page.getByTestId('social-retry-' + id);
                        assert.equal(await button.isEnabled(), id <= 2, 'Retry policy for log ' + id);
                        if (id > 2) await button.evaluate(element => element.click());
                    }
                    const unknown = settings.width < 768 ? f.page.getByTestId('social-log-mobile-6')
                        : f.page.getByTestId('social-retry-6').locator('xpath=ancestor::tr');
                    await unknown.locator('[data-copy-error]').click();
                    assert.equal(await f.page.evaluate(() => window.fixtureCopy), 'UnconfirmedExternalAcknowledgementFixture'.repeat(7));
                    assert.deepEqual(f.mutations, [], 'Protected rows cannot submit retries');
                    if (settings.width < 768) {
                        assert.equal(await f.page.getByTestId('social-target-mobile-list').isVisible(), true);
                        assert.equal(await f.page.getByTestId('social-log-mobile-list').isVisible(), true);
                        assert.ok((await f.page.getByTestId('social-retry-1').boundingBox()).height >= 44);
                        assert.ok((await f.page.getByTestId('social-log-mobile-6').innerText()).includes(f.t.socialPublishingRetryBlocked));
                    }
                    const panel = f.page.getByRole('tabpanel', { name: f.t.socialPublishingTab });
                    await panel.getByText(f.t.socialPublishingRetryPolicy, { exact: true }).waitFor();
                    for (const [key, value] of [['socialPublishingProcessing', '2'], ['socialPublishingUnknown', '1']]) {
                        const stat = panel.locator('.ant-statistic').filter({ hasText: f.t[key] });
                        assert.equal(await stat.locator('.ant-statistic-content-value').innerText(), value);
                    }
                    for (const [i, status] of states.entries()) {
                        assert.ok((await (settings.width < 768 ? f.page.getByTestId('social-log-mobile-' + (i + 1)) : f.page.getByTestId('social-retry-' + (i + 1)).locator('xpath=ancestor::tr')).innerText())
                            .includes(f.t.socialPublishingStatus[status] || status));
                    }
                    assert.ok(await f.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1),
                        'No document-wide horizontal overflow');
                    if (outputDir) {
                        fs.mkdirSync(outputDir, { recursive: true });
                        await panel.scrollIntoViewIfNeeded();
                        await f.page.screenshot({ path: path.join(outputDir, 'social-policy-' + settings.lang + '-' + settings.width + '.png') });
                        if (settings.width < 768) {
                            await f.page.getByTestId('social-log-mobile-6').scrollIntoViewIfNeeded();
                            await f.page.screenshot({ path: path.join(outputDir, 'social-log-' + settings.lang + '-' + settings.width + '.png') });
                        }
                    }
                } finally { await f.close(); }
            });
        }
        for (const { httpFailure, width } of [{ httpFailure: false, width: 1440 }, { httpFailure: true, width: 1440 }, { httpFailure: false, width: 360 }, { httpFailure: true, width: 390 }]) {
            await run((httpFailure ? 'HTTP failure still refreshes protected outcomes ' : 'HTTP 200 UNKNOWN is not published success ') + width, async () => {
                const f = await fixture(browser, { httpFailure, width });
                try {
                    await f.open();
                    const initialReads = { ...f.reads };
                    await f.page.getByTestId('social-retry-1').click();
                    const notification = f.page.locator(httpFailure ? '.ant-message-error' : '.ant-message-info');
                    await notification.filter({ hasText: httpFailure ? 'Fixture transport failed after submission' : f.t.socialPublishingResultRecorded }).waitFor();
                    await f.page.waitForFunction(() => document.querySelector('[data-testid="social-retry-1"]')?.disabled);
                    assert.equal(await f.page.locator('.ant-message-success').count(), 0);
                    assert.deepEqual(f.mutations, ['/api/admin/social-publishing/logs/1/retry']);
                    assert.ok(f.reads.logs > initialReads.logs && f.reads.overview > initialReads.overview);
                    await f.open();
                    assert.equal(await f.page.getByTestId('social-retry-1').isEnabled(), false, 'Reload cannot release UNKNOWN');
                } finally { await f.close(); }
            });
        }
        await run('mobile publish-now uncertain result is informational and refreshes logs', async () => {
            const f = await fixture(browser, { width: 430 });
            try {
                await f.open();
                await f.page.getByRole('button').filter({ hasText: f.t.socialPublishingPublishAll }).click();
                await f.page.locator('.ant-message-warning').filter({ hasText: f.t.socialPublishingUnknownExplain.replace('{{logId}}', '1') }).waitFor();
                await f.page.waitForFunction(() => document.querySelector('[data-testid="social-retry-1"]')?.disabled);
                assert.equal(await f.page.locator('.ant-message-success').count(), 0);
                assert.equal(f.reads.owned, 0);
                assert.deepEqual(f.mutations, ['/api/admin/social-publishing/publish-next']);
            } finally { await f.close(); }
        });
        for (const width of [390, 1440]) await run('manual empty Weibo queue opens a read-only preview at ' + width, async () => {
            const f = await fixture(browser, { lang: width === 390 ? 'zh' : 'en', width, publishOutcome: 'SKIPPED' });
            try {
                await f.open();
                const publish = f.page.getByText(f.t.socialPublishingPublish, { exact: true }).first();
                await publish.click();
                const dialog = f.page.getByRole('dialog', { name: f.t.socialPublishingOwnedWeiboPreviewTitle });
                await dialog.getByText('Fixture owned resource').waitFor();
                await dialog.getByText(f.t.socialPublishingWeiboEmptyQueue).waitFor();
                const next = '/api/admin/social-publishing/targets/1/publish-next';
                assert.equal(f.reads.owned, 1);
                assert.deepEqual(f.mutations, [next]);
                await dialog.locator('.ant-modal-footer .ant-btn').first().click();
                await dialog.waitFor({ state: 'hidden' });
                await f.page.getByTestId('social-publish-result').filter({ hasText: f.t.socialPublishingWeiboEmptyQueue }).waitFor();
                assert.equal(f.logs[0].status, 'PENDING');
                assert.ok(f.reads.logs > 1);
                assert.deepEqual(f.mutations, [next]);
                await publish.click();
                await dialog.getByText('Fixture owned resource').waitFor();
                await dialog.getByRole('button', { name: f.t.socialPublishingOwnedWeiboPublish, exact: true }).click();
                await f.page.getByTestId('social-publish-result').filter({ hasText: f.t.socialPublishingPostConfirmed.replace('{{logId}}', '22') }).waitFor();
                assert.deepEqual(f.mutations, [next, next, '/api/admin/social-publishing/targets/1/weibo-owned/22']);
                assert.equal(f.reads.owned, 2);
            } finally { await f.close(); }
        });
        for (const skipOverride of [{ targetId: 2 }, { logId: 1 }, { message: 'Target disabled' }]) {
            await run('no preview for a different skip response ' + JSON.stringify(skipOverride), async () => {
                const f = await fixture(browser, { publishOutcome: 'SKIPPED', skipOverride });
                try {
                    await f.open();
                    await f.page.getByText(f.t.socialPublishingPublish, { exact: true }).first().click();
                    await f.page.getByTestId('social-publish-result').waitFor();
                    assert.equal(f.reads.owned, 0);
                } finally { await f.close(); }
            });
        }
        await run('manual pending result warns against repeated clicks', async () => {
            const f = await fixture(browser, { width: 430, publishOutcome: 'PENDING' });
            try {
                await f.open();
                await f.page.getByTestId('social-target-mobile-1').getByRole('button', { name: f.t.socialPublishingPublish }).click();
                await f.page.locator('.ant-message-warning').filter({ hasText: f.t.socialPublishingPendingExplain.replace('{{logId}}', '1') }).waitFor();
            } finally { await f.close(); }
        });
        for (const [status, kind, key] of [
            ['PREPARE_FAILED', 'error', 'socialPublishingPrepareFailedExplain'],
            ['PUBLISHING', 'info', 'socialPublishingProcessingExplain'],
            ['POSTED', 'success', 'socialPublishingPostConfirmed'],
            ['UNKNOWN', 'warning', 'socialPublishingUnknownExplain'],
            ['FUTURE_STATE', 'warning', 'socialPublishingUnknownExplain'],
        ]) await run('manual publish preserves the last result for ' + status, async () => {
            const f = await fixture(browser, { width: 390, lang: 'zh', publishOutcome: status });
            try {
                await f.open();
                await f.page.getByTestId('social-target-mobile-1').getByRole('button', { name: f.t.socialPublishingPublish }).click();
                const text = f.t[key].replace('{{logId}}', '1');
                await f.page.locator('.ant-message-' + kind).filter({ hasText: text }).waitFor();
                await f.page.getByTestId('social-publish-result').filter({ hasText: text }).waitFor();
                assert.equal(f.reads.owned, 0);
                assert.deepEqual(f.mutations, ['/api/admin/social-publishing/targets/1/publish-next']);
            } finally { await f.close(); }
        });
        for (const [name, batchResult, key] of [
            ['single empty queue', { items: [{ targetId: 1, status: 'SKIPPED', message: 'No unposted resource candidate' }] }, 'socialPublishingNoCandidate'],
            ['nothing enabled', { items: [] }, 'socialPublishingNoEnabledTargets'],
            ['missing log ID', { items: [{ targetId: 1, status: 'UNKNOWN' }] }, 'socialPublishingUnconfirmed'],
            ['failure and processing counts', { posted: 0, pending: 0, processing: 1, failed: 1, unknown: 1, skipped: 0,
                items: [{ status: 'PREPARE_FAILED' }, { status: 'PREPARING' }, { status: 'FAILED' }] }, 'socialPublishingBatchSummary'],
        ]) await run('batch shows ' + name, async () => {
            const f = await fixture(browser, { batchResult });
            try {
                await f.open();
                await f.page.getByRole('button').filter({ hasText: f.t.socialPublishingPublishAll }).click();
                const text = f.t[key].replace(/{{(\w+)}}/g, (_, field) => batchResult[field]);
                await f.page.getByTestId('social-publish-result').filter({ hasText: text }).waitFor();
                assert.equal(await f.page.locator('.ant-message-success').count(), 0);
                assert.equal(f.reads.owned, 0);
                assert.deepEqual(f.mutations, ['/api/admin/social-publishing/publish-next']);
            } finally { await f.close(); }
        });
        await run('mobile target editing survives responsive layout changes and saves without publishing', async () => {
            const f = await fixture(browser, { lang: 'zh', width: 360 });
            try {
                await f.open();
                const card = f.page.getByTestId('social-target-mobile-1');
                await card.locator('summary').click();
                const title = '手机端长目标名称与LongTargetName'.repeat(3);
                await card.getByRole('textbox', { name: f.t.socialPublishingTarget, exact: true }).fill(title);
                await card.getByRole('spinbutton', { name: f.t.socialPublishingPosts, exact: true }).fill('2');
                await f.page.setViewportSize({ width: 1024, height: 1000 });
                await f.page.getByTestId('social-target-mobile-list').waitFor({ state: 'hidden' });
                await f.page.setViewportSize({ width: 360, height: 1000 });
                await card.waitFor(); await card.locator('summary').click();
                assert.equal(await card.getByRole('textbox', { name: f.t.socialPublishingTarget, exact: true }).inputValue(), title);
                assert.equal(await card.getByRole('spinbutton', { name: f.t.socialPublishingPosts, exact: true }).inputValue(), '2');
                await f.page.getByTestId('social-target-save-1').click();
                await f.page.locator('.ant-message-success').filter({ hasText: f.t.socialPublishingTargetSaved }).waitFor();
                assert.deepEqual(f.mutations, ['/api/admin/social-publishing/targets/1']);
                assert.equal(f.saved[0].name, title); assert.equal(f.saved[0].postsPerRun, 2);
                assert.equal(f.saved[0].autoPostEnabled, false);
                assert.ok(await f.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
            } finally { await f.close(); }
        });
        await run('mobile status filter remains usable and cannot enable uncertain retries', async () => {
            const f = await fixture(browser, { lang: 'zh', width: 390 });
            try {
                await f.open();
                await f.page.getByTestId('social-log-filters').getByRole('combobox', { name: f.t.filterByStatus, exact: true }).click();
                await f.page.getByTitle(f.t.socialPublishingStatus.UNKNOWN, { exact: true }).click();
                await f.page.getByTestId('social-retry-1').waitFor({ state: 'detached' });
                assert.equal(await f.page.getByTestId('social-retry-6').isEnabled(), false);
                assert.deepEqual(f.logQueries.at(-1), { page: '1', status: 'UNKNOWN' });
                assert.deepEqual(f.mutations, []);
            } finally { await f.close(); }
        });
        await run('mobile history pagination loads the requested page', async () => {
            const f = await fixture(browser, { width: 430, paged: true });
            try {
                await f.open();
                await f.page.getByRole('tabpanel', { name: f.t.socialPublishingTab }).locator('.ant-pagination-next').click();
                await f.page.getByTestId('social-retry-21').waitFor();
                assert.equal(await f.page.getByTestId('social-retry-1').count(), 0);
                assert.deepEqual(f.logQueries.at(-1), { page: '2', status: null });
                assert.equal(await f.page.getByTestId('social-retry-21').isEnabled(), false);
                assert.deepEqual(f.mutations, []);
            } finally { await f.close(); }
        });
    } finally {
        await browser.close();
        if (outputDir) {
            fs.mkdirSync(outputDir, { recursive: true });
            fs.writeFileSync(path.join(outputDir, 'social-publishing-browser-results.json'), JSON.stringify(results, null, 2));
        }
    }
}
main().catch(error => { console.error(error); process.exitCode = 1; });
