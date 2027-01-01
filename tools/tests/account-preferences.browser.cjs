// Run with WEB_TEST_BUILD_DIR pointing to the isolated production .next directory.
const assert = require('node:assert/strict');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const { base, fixture, json, translations, deferred, waitFor } = require('./fixtures/browser.cjs');

(async () => {
    assert.ok(process.env.WEB_TEST_BUILD_DIR, 'Production build required for single-request checks');
    const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge', headless: true });
    try {
        for (const [lang, width] of [['zh', 320], ['en', 1280]]) {
            const checks = [];
            const f = await fixture(browser, { lang, width, anonymous: true, onApi: async (route, url) => {
                if (url.pathname !== '/api/auth/registration-policy') return false;
                checks.push(url.searchParams.get('invite'));
                await json(route, { invitationEnabled: true, publicRegistrationEnabled: false,
                    registrationAllowed: true, inviteValid: true, emailVerificationEnabled: true });
                return true;
            } });
            const { page, t } = f;
            await page.goto(base + '/register?invite=original');
            const input = page.locator('main input[name=inviteCode]');
            await input.waitFor();
            assert.equal(await input.inputValue(), 'original');
            await input.fill('edited');
            await page.getByRole('button', { name: t.switchDark, exact: true }).click();
            await page.locator('html.dark').waitFor();
            assert.equal(await input.inputValue(), 'edited');
            await page.getByRole('button', { name: t.switchLanguage, exact: true }).click();
            const next = translations[lang === 'zh' ? 'en' : 'zh'];
            await page.getByRole('heading', { name: next.registerTitle }).waitFor();
            assert.equal(await input.inputValue(), 'edited');
            assert.deepEqual(checks, ['original']);
            // Ant Design inserts spacing between the characters of a two-character label.
            const check = page.getByRole('button', { name: lang === 'en' ? /^校\s*验$/ : next.registerCheckInvite });
            await Promise.all([
                page.waitForRequest(req => req.url().includes('registration-policy?invite=edited')),
                check.click(),
            ]);
            await f.overflow();
            assert.ok(f.requests.every(r => !r.path.startsWith('/api/auth/') || r.method === 'GET'));
            await f.done();
            console.log('PASS invitation and language', lang, width);
        }
        for (const edit of [false, true]) {
            const ready = deferred();
            const f = await fixture(browser, { lang: 'zh', width: 390, onApi: async (route, url) => {
                if (url.pathname !== '/api/auth/me') return false;
                await ready.promise;
                await json(route, { id: 1, username: 'fixture', nickname: '放映员', role: 'ADMIN' });
                return true;
            } });
            try {
                const { page, t } = f;
                await page.goto(base + '/profile', { waitUntil: 'domcontentloaded' });
                const nickname = page.locator('main input[name=nickname]');
                await waitFor(() => f.requests.some(r => r.path === '/api/auth/me'));
                await page.waitForFunction(() => document.querySelector('main input[name=nickname]')?.value === 'fixture');
                if (edit) await nickname.fill('Edited draft');
                ready.resolve();
                await page.getByRole('heading', { name: '放映员', exact: true }).waitFor();
                await page.getByRole('button', { name: t.switchLanguage, exact: true }).click();
                await page.getByRole('heading', { name: translations.en.profileBasicInfo, exact: true }).waitFor();
                assert.equal(await nickname.inputValue(), edit ? 'Edited draft' : '放映员');
                assert.deepEqual(f.requests.filter(r => r.path.startsWith('/api/auth/')).map(r => r.method), ['GET']);
                await f.overflow();
            } finally {
                ready.resolve();
                await f.done();
            }
            console.log('PASS profile refresh', edit ? 'keeps the nickname draft' : 'fills the latest nickname');
        }
        const f = await fixture(browser, { lang: 'zh', width: 390, onApi: async (route, url) => {
            if (url.pathname !== '/api/comments/message-board') return false;
            await json(route, { records: [{ id: 1, username: 'Reader', content: 'Example', upvotes: 0,
                createdAt: '2026-12-30T01:00:00Z', parentId: 0 }], total: 1, current: 1, pages: 1, size: 10 });
            return true;
        } });
        const { page, t } = f;
        await page.goto(base + '/messages');
        await page.getByRole('button', { name: t.reply, exact: true }).click();
        const editor = page.locator('main textarea');
        await editor.fill('Unsent reply');
        await page.getByRole('button', { name: t.switchLanguage, exact: true }).click();
        await page.getByRole('heading', { name: translations.en.messageBoard, exact: true }).waitFor();
        assert.equal(await editor.inputValue(), 'Unsent reply');
        assert.equal(await editor.getAttribute('aria-label'), translations.en.reply);
        assert.deepEqual(f.requests.filter(r => r.path.startsWith('/api/comments/')).map(r => r.method), ['GET']);
        await f.overflow();
        await f.done();
        console.log('PASS language switch keeps reply and draft');
    } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
