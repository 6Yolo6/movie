// Offline browser regression: every API is mocked; no production credentials or writes.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const baseURL = process.env.HOME_LOADING_BASE_URL || 'http://127.0.0.1:18083';
const outputDir = process.env.HOME_LOADING_OUTPUT_DIR;
const serveBuild = require('./fixtures/next-build.cjs');
const build = process.env.HOME_LOADING_BUILD_DIR && fs.realpathSync(process.env.HOME_LOADING_BUILD_DIR);
const target = new URL(baseURL);
if (!['127.0.0.1', 'localhost', '[::1]'].includes(target.hostname) || target.username || target.password) {
    throw new Error('HOME_LOADING_BASE_URL must be a credential-free loopback test server');
}
const filters = { genres: ['fixture genre'], regions: ['fixture region'], languages: ['fixture language'], years: ['2026'] };
const translations = Object.fromEntries(['en', 'zh'].map(lang => [lang,
    JSON.parse(fs.readFileSync(path.resolve(__dirname, `../../frontend/public/locales/${lang}/common.json`), 'utf8'))]));
const image = 'data:image/svg+xml,' + encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="300" height="450"><rect width="300" height="450" fill="#2563eb"/></svg>');
const movie = id => ({ id, titleCn: id, titleEn: id, category: 'mv', year: 2026, posterUrl: image,
    doubanScore: 8, imdbScore: 8, genres: ['fixture genre'], regions: ['fixture region'], languages: ['fixture language'] });
const pageData = (id, current = 1, total = 1, size = 30) => ({ records: id ? [movie(id)] : [], total, current, size, pages: Math.ceil(total / size) });
const homeData = () => ({ recentHot: pageData('featured-fixture', 1, 1, 8),
    mv: pageData('fixture-mv'), tv: pageData('fixture-tv'), ac: pageData('fixture-ac') });
const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done; }); return { promise, resolve }; };
async function within(promise) {
    let timer;
    try {
        return await Promise.race([promise, new Promise((_, reject) => {
            timer = setTimeout(() => reject(new Error('Timed out waiting for a fixture request')), 15000);
        })]);
    } finally { clearTimeout(timer); }
}
const json = (route, body, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });
const movieLink = (page, id) => page.locator(`a[href="/movie/${id}"]`);
const navigate = (page, query) => page.evaluate(query => window.history.pushState(null, '', `/?${query}`), query);

async function fixture(browser, options = {}) {
    const lang = options.lang || 'en';
    const context = await browser.newContext({ viewport: { width: options.width || 1280, height: 900 },
        locale: lang === 'zh' ? 'zh-CN' : 'en-US', hasTouch: Boolean(options.hasTouch), serviceWorkers: 'block' });
    await context.addInitScript(({ lang, ignoreAbort }) => {
        localStorage.setItem('i18nextLng', lang);
        if (ignoreAbort) {
            // Simulate a transport that finishes despite cancellation. State must still ignore it.
            const originalFetch = window.fetch.bind(window);
            window.fetch = (input, init) => originalFetch(input, { ...init, signal: undefined });
        }
    }, { lang, ignoreAbort: Boolean(options.ignoreAbort) });
    const page = await context.newPage();
    page.setDefaultTimeout(15000);
    const requests = [], failures = [], errors = [];
    page.on('pageerror', error => errors.push(error.message));
    page.on('console', message => {
        if (message.type() === 'error' && /hydration|Minified React/i.test(message.text())) errors.push(message.text());
    });
    page.on('requestfailed', request => failures.push(request.url()));
    await context.route('**/*', async route => {
        const url = new URL(route.request().url());
        if (url.origin !== target.origin) return route.abort();
        if (!url.pathname.startsWith('/api/')) {
            // Do not prefetch dynamic movie pages (and their server-side backend fetches).
            if (url.pathname.startsWith('/movie/')) return route.abort();
            return build ? serveBuild(route, build, url) : route.continue();
        }
        requests.push(url);
        if (url.pathname === '/api/movies/home') {
            return options.home ? options.home(route, url) : json(route, homeData());
        }
        if (url.pathname === '/api/movies/list') {
            assert.equal(url.searchParams.get('view'), 'card');
            return options.movies ? options.movies(route, url) : json(route, pageData('fixture-first'));
        }
        if (url.pathname === '/api/movies/filters') {
            return options.filters ? options.filters(route, url) : json(route, filters);
        }
        if (url.pathname === '/api/movies/hot-searches') return json(route, []);
        if (url.pathname.endsWith('/unread-count')) return json(route, { count: 0 });
        return json(route, {});
    });
    return { page, requests, failures, t: translations[lang],
        async close() { await context.close(); assert.deepEqual(errors, [], 'No runtime/hydration errors'); } };
}

async function checkSpotlightPoster(link, mobile) {
    const poster = await link.evaluate(async anchor => {
        const image = anchor.querySelector('img');
        await image.decode();
        const rect = image.getBoundingClientRect();
        const scale = Math.min(rect.width / image.naturalWidth, rect.height / image.naturalHeight);
        // Sample both edges and the centre, including the area formerly covered by the thumbnail strip.
        const points = [0.1, 0.5, 0.9];
        const inView = rect.left >= 0 && rect.right <= innerWidth && rect.top >= 0 && rect.bottom <= innerHeight;
        const unobstructed = inView && points.every(x => points.every(y => anchor.contains(
            document.elementFromPoint(rect.left + x * rect.width, rect.top + y * rect.height))));
        return { fit: getComputedStyle(image).objectFit, width: image.naturalWidth * scale, unobstructed };
    });
    assert.equal(poster.fit, 'contain', 'The entire portrait must fit without cropping');
    assert.ok(poster.width >= (mobile ? 110 : 180) && poster.width <= (mobile ? 220 : 320),
        'Readable poster width without excessive enlargement: ' + poster.width);
    assert.ok(poster.unobstructed, 'Poster edges and centre should remain in view and clickable');
}

async function main() {
    const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge', headless: true });
    const results = [];
    async function run(name, scenario) {
        await scenario();
        results.push({ name, status: 'passed' });
        console.log(`PASS ${name}`);
    }
    try {
        await run('one home request renders all three shelves and a single spotlight without filter requests', async () => {
            const f = await fixture(browser);
            try {
                await f.page.goto(baseURL, { waitUntil: 'domcontentloaded' });
                await movieLink(f.page, 'fixture-mv').waitFor();
                await movieLink(f.page, 'fixture-tv').waitFor();
                await movieLink(f.page, 'fixture-ac').waitFor();
                await movieLink(f.page, 'featured-fixture').first().waitFor();
                assert.equal(await f.page.getByTestId('film-spotlight').getByRole('button').count(), 0);
                assert.equal(f.requests.filter(url => url.pathname === '/api/movies/home').length, 1);
                assert.equal(f.requests.filter(url => url.pathname === '/api/movies/list').length, 0);
                assert.equal(f.requests.filter(url => url.pathname === '/api/movies/filters').length, 0);
            } finally { await f.close(); }
        });

        for (const [lang, width] of [['en', 1440], ['zh', 390]]) {
            await run('spotlight navigation and horizontal shelves at ' + width, async () => {
                const selection = (prefix, count, size) => ({
                    ...pageData(null, 1, count, size),
                    records: Array.from({ length: count }, (_, i) => movie(prefix + i)),
                });
                const recentHot = selection('featured-', 8, 8);
                recentHot.records[0].titleEn = 'A second title';
                const f = await fixture(browser, { lang, width, hasTouch: width < 740, home: route => json(route, {
                    ...homeData(), recentHot, mv: selection('movie-', 12, 30),
                }) });
                try {
                    await f.page.emulateMedia({ reducedMotion: 'reduce' });
                    await f.page.goto(baseURL, { waitUntil: 'domcontentloaded' });
                    const stage = f.page.getByTestId('film-spotlight');
                    const next = stage.getByRole('button', { name: f.t.nextMovie, exact: true });
                    const checkFilm = async id => {
                        await stage.getByRole('heading', { name: id, exact: true }).waitFor();
                        await stage.getByRole('link', { name: id, exact: true }).waitFor();
                        assert.equal(await stage.getByRole('link', { name: f.t.library.resources }).getAttribute('href'),
                            '/movie/' + id + '#movie-resources');
                        assert.equal(await stage.getByRole('link', { name: f.t.viewDetails }).getAttribute('href'), '/movie/' + id);
                    };
                    await checkFilm('featured-0');
                    await checkSpotlightPoster(stage.getByRole('link', { name: 'featured-0', exact: true }), width < 740);
                    const indicators = stage.locator('button[aria-pressed]');
                    assert.equal(await indicators.count(), recentHot.records.length);
                    assert.equal(await indicators.locator('img').count(), 0);
                    await stage.locator('a[href="/hot"]').click({ trial: true });
                    const details = stage.getByRole('link', { name: f.t.viewDetails });
                    const initialPosition = await details.boundingBox();
                    await next.click();
                    await checkFilm('featured-1');
                    const position = await details.boundingBox();
                    assert.ok(Math.abs(position.y - initialPosition.y) < 2, 'No jump for a missing second title');
                    await next.press('ArrowLeft');
                    await checkFilm('featured-0');
                    await stage.getByRole('button', { name: f.t.prevMovie, exact: true }).click();
                    await checkFilm('featured-7');
                    if (width < 740) {
                        await stage.evaluate(node => {
                            const touch = clientX => new Touch({ target: node, identifier: 1, clientX, clientY: 160 });
                            node.dispatchEvent(new TouchEvent('touchstart', { touches: [touch(90)], bubbles: true }));
                            node.dispatchEvent(new TouchEvent('touchend', { changedTouches: [touch(220)], bubbles: true }));
                        });
                        await checkFilm('featured-6');
                    }
                    await stage.getByRole('button', { name: /featured-0/, pressed: false }).click();
                    await checkFilm('featured-0');
                    const shelf = f.page.getByRole('region', { name: f.t.movies, exact: true });
                    const rail = shelf.getByRole('list');
                    const previous = shelf.getByRole('button', { name: f.t.prevGroup });
                    const forward = shelf.getByRole('button', { name: f.t.nextGroup });
                    await forward.waitFor();
                    assert.ok(await previous.isDisabled());
                    await forward.click();
                    await f.page.waitForFunction(node => node.scrollLeft > 1, await rail.elementHandle());
                    await previous.click();
                    await f.page.waitForFunction(node => node.scrollLeft <= 1, await rail.elementHandle());
                    assert.ok(await f.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
                    const historySize = await f.page.evaluate(() => history.length);
                    await next.click();
                    await next.click();
                    await checkFilm('featured-2');
                    assert.equal(await f.page.evaluate(() => history.length), historySize);
                    // Return to the same film even if the ranking changed while away.
                    recentHot.records.push(recentHot.records.shift());
                    await rail.evaluate(node => node.scrollTo({ left: node.scrollWidth, behavior: 'instant' }));
                    await previous.waitFor();
                    const left = await rail.evaluate(node => node.scrollLeft);
                    assert.ok(left > 1);
                    await shelf.getByRole('link', { name: f.t.viewAll }).click();
                    await f.page.waitForURL(url => url.searchParams.get('category') === 'mv' && url.searchParams.get('sort') === 'featured');
                    await f.page.locator('[data-sort="featured"][aria-pressed="true"]').waitFor({ state: 'attached' });
                    assert.equal(await f.page.getByTestId('movie-filters').locator('select').inputValue(), 'featured');
                    await f.page.locator('.film-grid a[href^="/movie/"]').first().waitFor();
                    const list = f.requests.find(url => url.pathname === '/api/movies/list');
                    assert.equal(list.searchParams.get('sort'), 'featured');
                    await f.page.getByTestId('movie-filters-toggle').waitFor();
                    await f.page.goBack();
                    await checkFilm('featured-2');
                    await rail.waitFor();
                    assert.ok(Math.abs(await rail.evaluate(node => node.scrollLeft) - left) < 2, 'shelf position restored');
                    assert.ok(await previous.isEnabled());
                    assert.ok(await forward.isDisabled());
                    // A fresh visit must not pick up another history entry's selection.
                    await next.click();
                    await checkFilm('featured-3');
                    await f.page.goto(baseURL + '/?visit=new', { waitUntil: 'domcontentloaded' });
                    await checkFilm('featured-1');
                    assert.equal(await rail.evaluate(node => node.scrollLeft), 0);
                } finally { await f.close(); }
            });
        }

        await run('a stalled home read expires and can be retried without reloading the page', async () => {
            let attempts = 0;
            const f = await fixture(browser, { home: route => {
                if (++attempts === 1) return; // Leave the request pending until the browser cancels it.
                return json(route, homeData());
            } });
            try {
                await f.page.goto(baseURL, { waitUntil: 'domcontentloaded' });
                await f.page.getByRole('alert').filter({ hasText: f.t.moviesLoadTimeout }).waitFor({ timeout: 30000 });
                assert.equal(attempts, 1);
                await f.page.getByRole('button', { name: f.t.retry, exact: true }).click();
                await movieLink(f.page, 'featured-fixture').first().waitFor();
                assert.equal(attempts, 2);
                assert.equal(await f.page.getByText(f.t.moviesLoadTimeout).count(), 0);
            } finally { await f.close(); }
        });

        for (const invalidPayload of [false, true]) {
            await run(invalidPayload ? 'invalid home pagination is retryable' : 'home HTTP failures are retryable', async () => {
                let attempts = 0;
                const f = await fixture(browser, { home: route => {
                    if (++attempts > 1) return json(route, homeData());
                    if (!invalidPayload) return json(route, {}, 503);
                    const invalid = homeData(); invalid.recentHot.size = 30;
                    return json(route, invalid);
                } });
                try {
                    await f.page.goto(baseURL, { waitUntil: 'domcontentloaded' });
                    await f.page.getByRole('alert').filter({ hasText: f.t.moviesLoadFailed }).waitFor();
                    await f.page.getByRole('button', { name: f.t.retry, exact: true }).click();
                    await movieLink(f.page, 'fixture-mv').waitFor();
                    await movieLink(f.page, 'fixture-tv').waitFor();
                    await movieLink(f.page, 'fixture-ac').waitFor();
                    assert.equal(attempts, 2);
                } finally { await f.close(); }
            });
        }

        for (const ignoreAbort of [false, true]) {
            await run(ignoreAbort ? 'late responses cannot overwrite newer movies or filters' : 'query changes cancel obsolete requests', async () => {
                const release = deferred(), oldMoviesStarted = deferred(), oldFiltersStarted = deferred();
                const oldDone = deferred();
                const f = await fixture(browser, { ignoreAbort,
                    movies: async (route, url) => {
                        if (url.searchParams.get('category') === 'mv') {
                            oldMoviesStarted.resolve(); await release.promise;
                            await json(route, pageData('stale-movie')); oldDone.resolve();
                        } else await json(route, pageData('current-movie'));
                    }, filters: async (route, url) => {
                        if (url.searchParams.get('category') === 'mv') {
                            oldFiltersStarted.resolve(); await release.promise;
                            await json(route, { ...filters, genres: ['stale genre'] });
                        } else await json(route, { ...filters, genres: ['current genre'] });
                    } });
                try {
                    await f.page.goto(`${baseURL}/?category=mv`, { waitUntil: 'domcontentloaded' });
                    await f.page.locator('[data-testid="movie-filters-toggle"][aria-expanded="true"]').waitFor();
                    await within(Promise.all([oldMoviesStarted.promise, oldFiltersStarted.promise]));
                    await navigate(f.page, 'category=tv');
                    await movieLink(f.page, 'current-movie').waitFor();
                    await f.page.getByText('current genre', { exact: true }).waitFor();
                    release.resolve();
                    await within(oldDone.promise);
                    await f.page.waitForLoadState('networkidle');
                    assert.equal(await movieLink(f.page, 'stale-movie').count(), 0);
                    assert.equal(await f.page.getByText('stale genre', { exact: true }).count(), 0);
                    assert.equal(await movieLink(f.page, 'current-movie').count(), 1);
                    if (!ignoreAbort) {
                        assert.ok(f.failures.some(url => url.includes('/api/movies/list?') && url.includes('category=mv')));
                        assert.ok(f.failures.some(url => url.includes('/api/movies/filters?category=mv')));
                    }
                } finally { release.resolve(); await f.close(); }
            });
        }

        await run('load-more is single-flight and an old page cannot append to a new query', async () => {
            const release = deferred(), started = deferred(), finished = deferred();
            let pageTwoRequests = 0;
            const f = await fixture(browser, { ignoreAbort: true, movies: async (route, url) => {
                if (url.searchParams.get('category') === 'tv') return json(route, pageData('new-query'));
                if (url.searchParams.get('page') === '2') {
                    pageTwoRequests++; started.resolve(); await release.promise;
                    await json(route, pageData('stale-page-two', 2, 61)); finished.resolve();
                } else await json(route, pageData('first-page', 1, 61));
            } });
            try {
                await f.page.goto(`${baseURL}/?category=mv`, { waitUntil: 'domcontentloaded' });
                await movieLink(f.page, 'first-page').waitFor();
                await f.page.getByRole('button', { name: f.t.loadMore, exact: true }).evaluate(button => { button.click(); button.click(); });
                await within(started.promise);
                await navigate(f.page, 'category=tv');
                await movieLink(f.page, 'new-query').waitFor();
                release.resolve(); await within(finished.promise);
                await f.page.waitForLoadState('networkidle');
                assert.equal(pageTwoRequests, 1, 'Repeated clicks must not duplicate the pending page');
                assert.equal(await movieLink(f.page, 'stale-page-two').count(), 0);
                assert.equal(await movieLink(f.page, 'first-page').count(), 0);
            } finally { release.resolve(); await f.close(); }
        });

        await run('HTTP errors on the first page are retryable rather than empty success', async () => {
            let attempts = 0;
            const f = await fixture(browser, { movies: (route, url) => {
                assert.equal(url.searchParams.get('page'), '1');
                return ++attempts === 1 ? json(route, { error: 'fixture failure' }, 503) : json(route, pageData('recovered-first'));
            } });
            try {
                await f.page.goto(`${baseURL}/?category=mv`, { waitUntil: 'domcontentloaded' });
                await f.page.getByRole('alert').filter({ hasText: f.t.moviesLoadFailed }).waitFor();
                await f.page.getByRole('button', { name: f.t.retry, exact: true }).click();
                await movieLink(f.page, 'recovered-first').waitFor();
                assert.equal(attempts, 2);
            } finally { await f.close(); }
        });

        await run('failed pagination keeps existing movies and retries the same page', async () => {
            let pageTwoAttempts = 0;
            const f = await fixture(browser, { movies: (route, url) => {
                const current = Number(url.searchParams.get('page'));
                assert.ok(current === 1 || current === 2);
                if (current === 1) return json(route, pageData('retained-first', 1, 60));
                return ++pageTwoAttempts === 1 ? json(route, {}, 500) : json(route, pageData('recovered-second', 2, 60));
            } });
            try {
                await f.page.goto(`${baseURL}/?category=mv`, { waitUntil: 'domcontentloaded' });
                await movieLink(f.page, 'retained-first').waitFor();
                await f.page.getByRole('button', { name: f.t.loadMore, exact: true }).click();
                await f.page.getByRole('alert').filter({ hasText: f.t.moviesLoadFailed }).waitFor();
                assert.equal(await movieLink(f.page, 'retained-first').count(), 1);
                await f.page.getByRole('button', { name: f.t.retry, exact: true }).click();
                await movieLink(f.page, 'recovered-second').waitFor();
                assert.equal(await movieLink(f.page, 'retained-first').count(), 1);
                assert.equal(pageTwoAttempts, 2);
                assert.equal(await f.page.getByRole('button', { name: f.t.loadMore, exact: true }).count(), 0);
            } finally { await f.close(); }
        });

        for (const [category, width, lang] of [['mv', 1440, 'zh'], ['tv', 390, 'zh'], ['ac', 360, 'en']]) {
            await run('compact filters, lazy search and sorting for ' + category + ' at ' + width, async () => {
                const regions = ['大陆', '美国', '日本', ...Array.from({ length: 120 }, (_, i) => '地区' + i)];
                const options = { genres: ['剧情', '动作'], languages: ['国语', '英语'], years: ['2026', '2025'] };
                let full = 0;
                const f = await fixture(browser, { lang, width, filters: (route, url) => {
                    assert.equal(url.searchParams.get('category'), category);
                    if (url.searchParams.get('compact') === 'true') return json(route, { ...options, regions: regions.slice(0, 20) });
                    full++;
                    return json(route, { ...options, regions });
                }, movies: route => json(route, { ...pageData('test'), records: [{ ...movie('test'), imdbScore: 9.1 }] }) });
                try {
                    const page = f.page;
                    await page.goto(baseURL + '/?category=' + category, { waitUntil: 'domcontentloaded' });
                    const filters = page.getByTestId('movie-filters');
                    const row = filters.locator('[data-field="region"]');
                    const toggle = row.getByRole('button', { name: f.t.catalog.expand, exact: true });
                    await toggle.waitFor();
                    assert.equal(await filters.getByRole('searchbox').count(), 4);
                    assert.equal(full, 0);
                    assert.equal(await row.getByText('地区119', { exact: true }).count(), 0);
                    const lines = await filters.locator('[data-field]').evaluateAll(rows => rows.map(r =>
                        new Set([...r.querySelectorAll('button[aria-pressed]')].filter(b =>
                            getComputedStyle(b).visibility === 'visible').map(b => b.offsetTop)).size));
                    assert.deepEqual(lines, [1, 1, 1, 1]);
                    await toggle.click();
                    await row.getByText('地区119', { exact: true }).waitFor();
                    assert.equal(await row.locator('button[aria-pressed]').count(), regions.length + 1);
                    await row.getByRole('button', { name: f.t.catalog.collapse, exact: true }).click();
                    const input = row.getByRole('searchbox');
                    await input.fill('missing');
                    await row.getByText(f.t.catalog.noMatch).waitFor();
                    await input.press('Escape');
                    await toggle.waitFor();
                    await input.fill('地区119');
                    await row.getByText('地区119', { exact: true }).waitFor();
                    assert.equal(full, 1);
                    assert.equal(f.requests.filter(url => url.pathname === '/api/movies/list').length, 1);
                    await input.press('Enter');
                    await page.waitForURL(url => url.searchParams.get('region') === '地区119');
                    await row.getByRole('button', { name: '地区119', exact: true, pressed: true }).waitFor();
                    assert.equal(await input.inputValue(), '');
                    const select = filters.getByRole('combobox');
                    assert.equal(await filters.locator('select option').count(), 9);
                    if (width < 1000) await select.selectOption('imdb');
                    else await filters.locator('[data-sort="imdb"]').click();
                    await page.waitForURL(url => url.searchParams.get('sort') === 'imdb' && url.searchParams.get('region') === '地区119');
                    await movieLink(page, 'test').getByText(/9\.1/).first().waitFor();
                    assert.equal(f.requests.filter(url => url.pathname === '/api/movies/list').at(-1).searchParams.get('sort'), 'imdb');
                    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
                } finally { await f.close(); }
            });
        }

        for (const width of [360, 375, 390, 430]) {
            await run('filter errors stay local and can be retried on mobile ' + width, async () => {
                let attempts = 0;
                const f = await fixture(browser, { lang: 'zh', width, filters: route => ++attempts === 1
                    ? json(route, {}, 503) : json(route, filters) });
                try {
                    await f.page.goto(`${baseURL}/?category=mv`, { waitUntil: 'domcontentloaded' });
                    await movieLink(f.page, 'fixture-first').waitFor();
                    await f.page.locator('[data-testid="movie-filters-toggle"][aria-expanded="true"]').waitFor();
                    const notice = f.page.getByRole('alert').filter({ hasText: f.t.movieFiltersLoadFailed });
                    await notice.waitFor();
                    await notice.getByRole('button').click();
                    await f.page.getByText('fixture language', { exact: true }).waitFor();
                    assert.equal(attempts, 2);
                    assert.equal(await movieLink(f.page, 'fixture-first').count(), 1);
                    assert.ok(await f.page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), 'No mobile horizontal overflow');
                    if (outputDir) {
                        fs.mkdirSync(outputDir, { recursive: true });
                        await f.page.screenshot({ path: path.join(outputDir, 'home-loading-mobile-' + width + '.png'), fullPage: true });
                    }
                } finally { await f.close(); }
            });
        }
        if (outputDir) {
            fs.mkdirSync(outputDir, { recursive: true });
            fs.writeFileSync(path.join(outputDir, 'home-loading-results.json'), JSON.stringify({ baseURL, results }, null, 2));
        }
        console.log(JSON.stringify({ baseURL, results }, null, 2));
    } finally { await browser.close(); }
}
main().catch(error => { console.error(error); process.exitCode = 1; });
