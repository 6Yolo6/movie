const assert = require('node:assert/strict');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const { base, fixture, json } = require('./fixtures/browser.cjs');
const { movieData } = require('./fixtures/monitoring-resources.cjs');

async function checkHomeReturn(browser, options) {
    const films = Array.from({ length: 16 }, (_, i) => ({
        ...movieData('fixture-mixed').movie, id: 'fixture-shelf-' + i, titleCn: 'Film ' + i,
    }));
    const list = (records, size = 30) => ({ records, total: records.length, size, current: 1, pages: records.length ? 1 : 0 });
    const recent = films.slice(0, 3);
    const f = await fixture(browser, { ...options, anonymous: true, onApi: async (route, url) => {
        if (url.pathname !== '/api/movies/home') return false;
        await json(route, { recentHot: list(recent, 8), mv: list([]), tv: list([]), ac: list(films) });
        return true;
    } });
    try {
        const { page, t } = f;
        await page.goto(base + '/');
        const stage = page.getByTestId('film-spotlight');
        await stage.getByRole('button', { name: t.nextMovie, exact: true }).click();
        await stage.getByRole('link', { name: t.viewDetails }).click();
        await page.locator('a[href="#movie-resources"]').click();
        await page.waitForURL(url => url.hash === '#movie-resources');
        await page.goBack();
        await page.goBack();
        await stage.getByRole('heading', { name: 'Film 1', exact: true }).waitFor();

        const card = page.locator('a[href="/movie/fixture-shelf-15"]');
        await card.scrollIntoViewIfNeeded();
        await card.press('Enter');
        await page.locator('#movie-resources').waitFor();
        recent.splice(1, 1); // If the selected film left the ranking, show the new first film.
        await page.goBack();
        await stage.getByRole('heading', { name: 'Film 0', exact: true }).waitFor();
        await card.waitFor();
        assert.ok(await card.evaluate(node => {
            const rect = node.getBoundingClientRect();
            return node === document.activeElement && rect.left >= 0 && rect.right <= innerWidth
                && rect.top >= document.querySelector('nav').getBoundingClientRect().bottom && rect.bottom <= innerHeight;
        }), 'keyboard focus and visible shelf position restored');
    } finally { await f.done(); }
}

(async () => {
    const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge', headless: true });
    const results = [];
    try {
        for (const options of [{lang:'zh',width:1440},{lang:'en',width:390,theme:'dark'}]) {
            await checkHomeReturn(browser, options);
            console.log('PASS spotlight, resource anchor and shelf return at ' + options.width);
            let fail = false;
            const related = [{ id:'fixture-p2p', titleCn:'相关影片', year:2026, rating:8.1, genres:['科幻'], posterUrl:movieData('fixture-p2p').movie.posterUrl }];
            const f = await fixture(browser, {...options, onApi: async (route, url) => {
                if (url.pathname.endsWith('/recommendations')) { await json(route, related, fail ? 503 : 200); return true; }
                if (url.pathname === '/api/ai/status') { await json(route, {available:true,catalogAvailable:true}); return true; }
                if (url.pathname === '/api/ai/query') { await json(route, {status:'SUCCEEDED',result:{answer:'fixture recommendation',catalog:{kind:'recommendation',total:1},evidence:[{tool:'recommendMovies',queriedAt:'2026-10-21T00:00:00Z',movies:related}]}}); return true; }
                return false;
            }});
            await f.page.goto(base+'/ai-assistant');
            await f.page.getByRole('button',{name:f.t.aiGuessYouLike,exact:true}).click();
            await f.page.getByText('fixture recommendation',{exact:true}).waitFor();
            const link = f.page.locator('main a[href="/movie/fixture-p2p"]');
            assert.equal(await link.getAttribute('target'),'_blank');
            const popupPromise = f.page.waitForEvent('popup'); await link.click(); const popup = await popupPromise;
            await popup.waitForLoadState('domcontentloaded');
            assert.equal(f.page.url(),base+'/ai-assistant');
            await popup.close(); assert.equal(await f.page.getByText('fixture recommendation',{exact:true}).count(),1);
            await f.page.goto(base+'/movie/fixture-mixed');
            const section = f.page.getByTestId('related-movies');
            await section.getByText('相关影片',{exact:true}).waitFor();
            assert.equal(await section.locator('a').getAttribute('target'),'_blank');
            await f.overflow();
            fail=true; await f.page.reload(); await f.page.getByText(f.t.relatedMoviesFailed,{exact:true}).waitFor();
            related[0].posterUrl = '/missing-poster.png';
            await f.page.route('**/missing-poster.png', route => route.fulfill({ status: 404, body: '' }));
            fail=false; await section.getByRole('button').click();
            await section.getByText('相关影片',{exact:true}).waitFor();
            const image = section.locator('img');
            await image.scrollIntoViewIfNeeded();
            await section.locator('img[src="/poster-placeholder.svg"]').waitFor();
            await image.evaluate(node => node.decode());
            results.push({...options,posterFallback:true,newTabPreservesChat:true,relatedTitles:true,retry:true}); await f.done();
        }
        console.log(JSON.stringify(results));
    } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode=1; });
