// Use WEB_TEST_BUILD_DIR or a loopback frontend, with all jobs served by the test.
const assert = require('node:assert/strict');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const { base, fixture, json } = require('./fixtures/browser.cjs');

async function cancellation(browser, lang, width) {
    const queries = [], cancellations = [], polls = [];
    const f = await fixture(browser, { lang, width, onApi: async (route, url) => {
        const request = route.request();
        if (url.pathname === '/api/ai/status') {
            await json(route, { available: true });
        } else if (url.pathname === '/api/ai/query') {
            queries.push(request.postDataJSON());
            await json(route, { jobId: 'job-' + queries.length, status: 'QUEUED' });
        } else if (url.pathname.startsWith('/api/ai/jobs/')) {
            const jobId = url.pathname.split('/').pop();
            const success = { jobId, status: 'SUCCEEDED', result: { answer: 'Finished ' + jobId, evidence: [] } };
            if (request.method() === 'DELETE') {
                cancellations.push(jobId);
                if (jobId === 'job-1') await json(route, { jobId, status: 'FAILED', message: '问答已取消' });
                else if (jobId === 'job-2') await json(route, success);
                else await json(route, {}, 503);
            } else {
                polls.push(jobId);
                await json(route, success);
            }
        } else return false;
        return true;
    } });
    const { page, t } = f;
    try {
        await page.goto(base + '/ai-assistant?q=first');
        const editor = page.getByRole('textbox', { name: t.aiPlaceholder });
        const stop = page.getByRole('button', { name: t.discovery.questionStop });
        await editor.waitFor();
        assert.equal(await editor.inputValue(), 'first');
        await editor.press('Enter');
        await stop.waitFor();
        await editor.fill('next');
        await editor.press('Enter');
        await stop.click();
        await page.getByText(t.discovery.stopped, { exact: true }).waitFor();
        assert.equal(await editor.inputValue(), 'next');
        assert.equal(queries.length, 1);

        // A completed job wins the race with DELETE and becomes the next conversation context.
        await editor.press('Enter');
        await stop.click();
        await page.getByText('Finished job-2', { exact: true }).waitFor();
        assert.deepEqual(queries[1].history, []);
        await editor.fill('third');
        await editor.press('Enter');
        await stop.click();
        await page.getByText(t.discovery.cancelFailed, { exact: true }).waitFor();
        await page.getByText('Finished job-3', { exact: true }).waitFor();
        assert.equal(queries[2].previousJobId, 'job-2');
        assert.deepEqual(cancellations, ['job-1', 'job-2', 'job-3']);
        assert.deepEqual(polls, ['job-3']);
        assert.equal(await stop.count(), 0);
        await f.overflow();
        console.log('PASS', lang, width, 'cancel with draft, concurrent completion, polling recovery');
    } finally { await f.done(); }
}

(async () => {
    const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge', headless: true });
    try {
        await cancellation(browser, 'zh', 360);
        await cancellation(browser, 'en', 1280);
    } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
