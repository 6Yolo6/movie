// 顶部搜索热词与筛选收起验收（所有 API 均被 mock）。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const puppeteer = require(process.env.PUPPETEER_MODULE_PATH || 'puppeteer-core');
const base = process.env.WEB_TEST_BASE_URL || 'http://127.0.0.1:18080';
const outDir = process.env.SCREENSHOT_DIR || path.resolve(__dirname, '../../.artifacts');

const hotSearches = [
    { keyword: '沙丘 2', count: 31 },
    { keyword: '繁花', count: 12 },
    { keyword: '庆余年', count: 9 },
    { keyword: '流浪地球', count: 8 },
    { keyword: '名侦探柯南：独眼的残像（普通话与原声双语特别放映版）', count: 7 },
    { keyword: 'Arrival', count: 6 },
    { keyword: '星际穿越', count: 5 },
    { keyword: 'LongUnbrokenMovieTitleForNarrowScreenWrapping', count: 4 },
];
const expectedTerms = hotSearches.map(({ keyword }, i) => `${i + 1}. ${keyword}`);

async function checkHotTerms(page, parent) {
    const panel = parent + ' [data-testid="hot-searches"]';
    await page.waitForSelector(panel + ' [data-hot-keyword]', { visible: true, timeout: 15000 });
    const sizes = await page.$eval(panel, root => [...root.querySelectorAll('[data-hot-keyword]')].map(button => {
        const range = document.createRange();
        range.selectNodeContents(button);
        const box = button.getBoundingClientRect();
        return {
            text: button.textContent.trim(),
            font: getComputedStyle(button).fontSize,
            width: button.clientWidth, height: button.clientHeight,
            fits: button.scrollWidth <= button.clientWidth + 1 && button.scrollHeight <= button.clientHeight + 1
                && button.clientWidth <= root.clientWidth
                && [...range.getClientRects()].every(rect =>
                    rect.left >= box.left - 1 && rect.right <= box.right + 1 &&
                    rect.top >= box.top - 1 && rect.bottom <= box.bottom + 1),
        };
    }));
    assert.deepEqual(sizes.map(item => item.text), expectedTerms);
    for (const item of sizes) {
        assert.ok(item.fits, '热词文字不能被裁剪 ' + JSON.stringify(item));
        assert.equal(item.font, '14px');
        assert.ok(item.height >= 40);
    }
    assert.ok(sizes.at(-1).height > sizes[1].height, '连续长词应换行并撑高按钮');
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    return sizes.map(item => item.text);
}
const filters = {
    genres: ['剧情', '动作'],
    regions: ['中国大陆', '美国'],
    languages: ['国语', '英语'],
    years: ['2024', '2023'],
};

(async () => {
    fs.mkdirSync(outDir, { recursive: true });
    const browser = await puppeteer.launch({ executablePath: process.env.BROWSER_EXECUTABLE, headless: true });
    try {
        const page = await browser.newPage();
        await page.setViewport({ width: 1440, height: 1000 });
        await page.evaluateOnNewDocument(() => localStorage.setItem('i18nextLng', 'zh'));
        const errors = [];
        page.on('pageerror', error => errors.push(error.message));
        page.on('console', message => {
            if (message.type() === 'error' && /hydration|Minified React/i.test(message.text())) errors.push(message.text());
        });
        const requested = [];
        await page.setRequestInterception(true);
        page.on('request', request => {
            const url = new URL(request.url());
            if (url.origin !== base) return void request.abort();
            if (!url.pathname.startsWith('/api/')) return void request.continue();
            const respond = (body, status = 200) => void request.respond({ status, contentType: 'application/json', body: JSON.stringify(body) });
            if (url.pathname === '/api/movies/home') {
                const empty = { records: [], total: 0, current: 1, size: 30, pages: 0 };
                return respond({ mv: empty, tv: empty, ac: empty, recentHot: { ...empty, size: 8 } });
            }
            if (url.pathname === '/api/movies/hot-searches') {
                requested.push(`hot:${url.searchParams.get('days')}/${url.searchParams.get('limit')}`);
                return respond(hotSearches);
            }
            if (url.pathname === '/api/movies/filters') { requested.push('filters'); return respond(filters); }
            if (url.pathname === '/api/movies/list') { requested.push('list'); return respond({ records: [], total: 0, current: 1, size: 30, pages: 0 }); }
            if (url.pathname === '/api/notifications/unread-count') return respond({ count: 0 });
            return respond({});
        });

        // 1) 首页顶部搜索：火焰按钮打开“最近热门搜索”面板
        await page.goto(`${base}/`, { waitUntil: 'networkidle0', timeout: 60000 });
        await page.waitForSelector('[aria-label="最近热门搜索"]', { timeout: 30000 });
        assert.equal(await page.$('[data-testid="movie-filters"]'), null, '首页落地页不应显示筛选面板');
        await page.click('[aria-label="最近热门搜索"]');
        const hotTerms = await checkHotTerms(page, 'nav');
        assert.ok(requested.some(item => item.startsWith('hot:7/8')), '顶部热词应请求近 7 天 8 条，实际：' + JSON.stringify(requested));
        await page.screenshot({ path: path.join(outDir, 'hot-search-panel-desktop.png'), fullPage: false });
        await page.setViewport({ width: 768, height: 320 });
        await checkHotTerms(page, 'nav');
        await page.focus('[data-hot-keyword="' + hotSearches.at(-1).keyword + '"]');
        await page.waitForFunction(() => {
            const last = document.activeElement.getBoundingClientRect();
            return last.top >= 0 && last.bottom <= innerHeight && last.right <= innerWidth && last.left >= 0;
        }, { timeout: 3000 });
        await page.setViewport({ width: 1440, height: 1000 });

        await page.focus('[data-hot-keyword="繁花"]');
        await page.keyboard.press('Escape');
        assert.equal(await page.$eval('[aria-label="最近热门搜索"]', button => document.activeElement === button && button.getAttribute('aria-expanded') === 'false'), true);

        // 2) 聚焦输入框后，点击热词直接搜索。部分浏览器点击按钮不会转移焦点。
        await page.focus('nav input[name="keyword"]');
        await page.waitForSelector('[data-hot-keyword="繁花"]');
        await page.$eval('nav input[name="keyword"]', input => input.blur());
        await page.click('[data-hot-keyword="繁花"]');
        await page.waitForFunction(() => decodeURIComponent(window.location.search).includes('keyword=繁花'), { timeout: 15000 });
        assert.equal(await page.$('[data-testid="hot-searches"]'), null, '跳转后热词面板应关闭');
        const search = 'nav input[name="keyword"]';
        await page.waitForFunction(selector => document.querySelector(selector)?.value === '繁花', {}, search);
        await page.focus(search);
        await page.waitForSelector('[data-testid="hot-searches"]');
        await page.keyboard.press('Escape');
        await page.waitForSelector('[data-testid="hot-searches"]', { hidden: true });
        assert.equal(await page.$eval(search, input => document.activeElement === input), true);
        assert.equal(await page.$eval(search, input => input.value), '繁花', 'Escape 应先关闭热词面板，保留当前关键词');

        // 3) 搜索结果页：筛选默认收起，只保留排序
        await page.waitForSelector('[data-testid="movie-filters-toggle"]', { timeout: 15000 });
        assert.equal(await page.$eval('[data-testid="movie-filters-toggle"]', node => node.getAttribute('aria-expanded')), 'false', '筛选面板默认应为收起');
        let bodyText = await page.$eval('body', node => node.innerText);
        assert.ok(bodyText.includes('排序'), '收起状态仍应显示排序');
        assert.ok(!bodyText.includes('美国') && !bodyText.includes('国语'), '收起状态不应渲染筛选选项，实际：' + bodyText.slice(0, 200));
        await page.click('[data-testid="movie-filters-toggle"]');
        await page.waitForFunction(() => document.querySelector('[data-testid="movie-filters-toggle"]').getAttribute('aria-expanded') === 'true', { timeout: 15000 });
        await page.waitForFunction(() => document.querySelector('[data-testid="movie-filters"]')?.innerText.includes('美国'));
        bodyText = await page.$eval('body', node => node.innerText);
        assert.ok(bodyText.includes('美国') && bodyText.includes('国语') && bodyText.includes('2024'), '展开后应显示地区/语言/年份选项');
        await page.screenshot({ path: path.join(outDir, 'movie-filters-expanded.png'), fullPage: false });

        const clearSearch = 'nav button[aria-label="清除搜索"]';
        await page.click(clearSearch);
        await page.waitForFunction(() => !location.search && !document.querySelector('[data-testid="movie-filters-toggle"]'));
        assert.equal(await page.$eval(search, input => input.value), '');
        await page.waitForSelector(clearSearch, { hidden: true });

        // 4) 分类页已选筛选：收起时显示可清除摘要
        await page.goto(`${base}/?category=mv&genre=${encodeURIComponent('动作')}`, { waitUntil: 'networkidle0', timeout: 60000 });
        await page.waitForSelector('[data-testid="movie-filters-summary"]', { timeout: 30000 });
        const summary = await page.$eval('[data-testid="movie-filters-summary"]', node => node.innerText);
        assert.ok(summary.includes('动作'), '摘要应显示当前类型筛选，实际：' + summary);
        assert.ok(summary.includes('清除全部'), '摘要应提供清除全部入口，实际：' + summary);
        const toggle = '[data-testid="movie-filters-toggle"]';
        assert.equal(await page.$eval(toggle, node => node.getAttribute('aria-expanded')), 'true', '分类页默认展示所有筛选行');
        await page.click(toggle);
        await page.waitForSelector('#catalog-options', { hidden: true });
        assert.ok(await page.$('[data-testid="movie-filters-summary"]'), '收起后仍保留筛选摘要');
        await page.screenshot({ path: path.join(outDir, 'movie-filters-collapsed.png'), fullPage: false });

        // 清除尚未提交的输入不应丢失当前分类和筛选。
        const filteredUrl = page.url();
        await page.type(search, 'draft');
        await page.focus(search);
        await page.keyboard.press('Tab');
        await page.waitForSelector(clearSearch + ':focus');
        await page.keyboard.press('Enter');
        await page.waitForSelector(clearSearch, { hidden: true });
        assert.equal(await page.$eval(search, input => document.activeElement === input && !input.value), true);
        await page.keyboard.press('Escape');
        assert.equal(page.url(), filteredUrl);

        await page.click('[data-testid="movie-filters-summary"] button');
        await page.waitForFunction(() => !decodeURIComponent(window.location.search).includes('genre='), { timeout: 15000 });
        assert.equal(await page.$('[data-testid="movie-filters-summary"]'), null, '清除后不应再显示摘要');

        // 5) 移动端抽屉：搜索框聚焦后直接展示热词
        await page.setViewport({ width: 390, height: 844 });
        await page.goto(`${base}/`, { waitUntil: 'networkidle0', timeout: 60000 });
        await page.click('nav button[data-testid="drawer-trigger"][aria-label="菜单"]');
        const drawerInput = '.ant-drawer input[name="keyword"]';
        await page.locator(drawerInput).setTimeout(15000).click();
        await checkHotTerms(page, '.ant-drawer');
        await page.screenshot({ path: path.join(outDir, 'hot-search-mobile-drawer.png'), fullPage: false });
        await page.setViewport({ width: 320, height: 568 });
        await checkHotTerms(page, '.ant-drawer');
        const longTerm = hotSearches[4].keyword;
        await page.click('.ant-drawer [data-hot-keyword="' + longTerm + '"]');
        await page.waitForFunction(term => new URLSearchParams(location.search).get('keyword') === term, {}, longTerm);
        await page.waitForSelector(drawerInput, { hidden: true });

        // 6) 移动端独立搜索入口应直接聚焦，提交后关闭抽屉并保留完整关键词
        const searchLabel = await page.$eval(search, input => input.getAttribute('aria-label'));
        await page.locator(`nav button[type="button"][aria-label="${searchLabel}"]`).click();
        await page.waitForFunction(selector => document.activeElement?.matches(selector), {}, drawerInput);
        await page.$eval(drawerInput, input => input.select());
        await page.keyboard.sendCharacter('  沙丘 2  ');
        await page.keyboard.press('Enter');
        await page.waitForFunction(() => new URLSearchParams(location.search).get('keyword') === '沙丘 2');
        await page.waitForSelector(drawerInput, { hidden: true });
        assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), '手机搜索页面不应横向溢出');

        assert.equal(errors.length, 0, `页面不应有 JS 错误: ${errors.join('; ')}`);
        console.log(JSON.stringify({ ok: true, requests: requested, hotTerms }, null, 2));
    } finally {
        await browser.close();
    }
})().catch(error => { console.error(error.stack || error.message); process.exit(1); });
