import assert from 'node:assert/strict';
import test from 'node:test';
import { createRequire } from 'node:module';
import { runOfflineReact } from './helpers/offline-react.mjs';

const require = createRequire(import.meta.url);
const ts = require('typescript');
const source = await import('node:fs/promises').then(fs => fs.readFile(new URL('../src/lib/monitoringResources.ts', import.meta.url), 'utf8'));
const exported = {};
new Function('exports', ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
}).outputText)(exported);

const summary = { total: 43, normal: 31, invalid: 5, suspectedInvalid: 3, unknown: 4 };
const record = (id, overrides = {}) => ({ id, movieId: id, movieTitle: `Movie ${id}`, movieCategory: 'tv',
    gyingMovieKey: `tv/${id}`, name: `Resource ${id}`, type: 'DISK', provider: 'QUARK', linkStatus: 'INVALID', ...overrides });
const payload = (records, values = {}) => ({ summary, records, total: records.length, page: 1, size: 20,
    pages: records.length ? 1 : 0, ...values });

test('resource link statuses count NORMAL only as valid; unknown values remain a separate bucket', () => {
    for (const value of [null, undefined, '', 'unrecognized', 'SUSPECTED_INVALID']) {
        if (value === 'SUSPECTED_INVALID') assert.equal(exported.normalizeResourceLinkStatus(value), value);
        else assert.equal(exported.normalizeResourceLinkStatus(value), 'UNKNOWN');
    }
    assert.equal(exported.normalizeResourceLinkStatus(' normal '), 'NORMAL');
    assert.equal(exported.normalizeResourceLinkStatus('invalid'), 'INVALID');
});

test('resource monitoring parser validates complete aggregates and server pagination', () => {
    const page = exported.parseResourceMonitorPage(payload([
        record(1), record(2, { linkStatus: 'UNKNOWN', gyingMovieKey: null }),
    ], { total: 41, page: 3, size: 20, pages: 3 }));
    assert.equal(page.summary.invalid, 5);
    assert.equal(page.records[1].linkStatus, 'UNKNOWN');
    assert.equal(page.total, 41);
    assert.equal(page.page, 3);
    assert.equal(page.pages, 3);
    assert.throws(() => exported.parseResourceMonitorPage({ ...payload([]), summary: { total: 3 } }));
    assert.throws(() => exported.parseResourceMonitorPage(payload([record(1)], { page: 0 })));
    assert.throws(() => exported.parseResourceMonitorPage(payload([record(1)], { total: 100, pages: 1 })));
    assert.equal(exported.parseResourceMonitorPage(payload([], { total: 0, page: 1, pages: 0 })).pages, 0);
});

test('resource queries preserve literal keywords and repair keys are deduplicated and bounded', () => {
    const url = new URL(exported.resourceMonitorUrl({ provider: 'all', keyword: ' A&B + 测试 ',
        linkStatus: 'INVALID', page: 4, size: 50 }), 'http://fixture');
    assert.equal(url.pathname, '/api/admin/monitoring/resources');
    assert.equal(url.searchParams.get('provider'), 'all');
    assert.equal(url.searchParams.get('keyword'), 'A&B + 测试');
    assert.equal(url.searchParams.get('linkStatus'), 'INVALID');
    assert.equal(url.searchParams.get('page'), '4');
    const rows = [record(1, { gyingMovieKey: ' tv/VPL8 ' }), record(2, { gyingMovieKey: 'tv/VPL8' }),
        ...Array.from({ length: 110 }, (_, index) => record(index + 3))];
    const keys = exported.resourceRepairKeys(rows);
    assert.equal(keys[0], 'tv/VPL8');
    assert.equal(keys.length, 100);
    assert.equal(new Set(keys).size, keys.length);
});

async function resourceMonitorSuite({ React, createRoot, loadPage, loadModule }) {
    const same = (actual, expected, label) => {
        if (JSON.stringify(actual) !== JSON.stringify(expected)) throw new Error(`${label}: ${JSON.stringify(actual)} !== ${JSON.stringify(expected)}`);
    };
    const truth = (value, label) => { if (!value) throw new Error(label); };
    const container = document.createElement('div');
    document.body.append(container);
    const root = createRoot(container);
    const calls = [];
    const summary = { total: 43, normal: 31, invalid: 5, suspectedInvalid: 3, unknown: 4 };
    let activeSummary = summary;
    let holdRepairStart = false;
    let releaseRepairStart;
    let failJob = false;
    let failJobLookup = false;
    const fixtureRecord = (id, overrides = {}) => ({ id, movieId: id, movieTitle: `Movie ${id}`, movieCategory: 'tv',
        gyingMovieKey: `tv/${id}`, name: `Resource ${id}`, type: 'DISK', provider: 'QUARK', linkStatus: 'INVALID', ...overrides });
    const fixturePayload = (records, values = {}) => ({ summary, records, total: records.length, page: 1, size: 20,
        pages: records.length ? 1 : 0, ...values });
    const recordA = fixtureRecord(1, { movieTitle: 'VPL8', gyingMovieKey: 'tv/VPL8' });
    const recordB = fixtureRecord(2, { movieTitle: 'VPL8 season', gyingMovieKey: 'tv/VPL8' });
    let responsePage = fixturePayload([recordA, recordB, fixtureRecord(3, { provider: 'BAIDU', gyingMovieKey: null }),
        fixtureRecord(4, { linkStatus: 'NORMAL' }), fixtureRecord(5, { linkStatus: 'UNKNOWN', gyingMovieKey: null })]);

    const resolveRequest = (path, options = {}) => {
        const url = new URL(path, 'http://fixture');
        calls.push({ path: url.pathname, params: url.searchParams, method: options.method || 'GET', body: options.body });
        if (url.pathname === '/api/admin/monitoring/resources') {
            let records = responsePage.records;
            const linkStatus = url.searchParams.get('linkStatus');
            if (linkStatus !== 'all') records = records.filter(row => row.linkStatus === linkStatus);
            const keyword = url.searchParams.get('keyword')?.toLowerCase();
            if (keyword) records = records.filter(row => `${row.movieTitle} ${row.name} ${row.movieId}`.toLowerCase().includes(keyword));
            const page = Number(url.searchParams.get('page') || 1);
            const size = Number(url.searchParams.get('size') || 20);
            const total = records.length;
            return Promise.resolve({ summary: activeSummary, records: records.slice((page - 1) * size, page * size), total,
                page, size, pages: total ? Math.ceil(total / size) : 0, linkStatus });
        }
        if (url.pathname === '/api/admin/gying-source/published-resources/repair-by-ids' && options.method === 'POST') {
            if (holdRepairStart) return new Promise(resolve => { releaseRepairStart = resolve; });
            return Promise.resolve({ jobId: 'fixture-job', status: 'PENDING' });
        }
        if (url.pathname === '/api/admin/gying-source/jobs/fixture-job') {
            if (failJobLookup) return Promise.reject(new Error('fixture status read failed'));
            if (!failJob) activeSummary = { total: 42, normal: 30, invalid: 6, suspectedInvalid: 3, unknown: 3 };
            return Promise.resolve(failJob
                ? { jobId: 'fixture-job', status: 'FAILED', errors: ['fixture failure'] }
                : { jobId: 'fixture-job', status: 'SUCCEEDED', result: { repaired: 1 } });
        }
        throw new Error(`Unexpected fixture API route ${url.pathname}`);
    };
    const capture = (name, tag = 'div') => function FixtureComponent(props) {
        const { children, ...rest } = props;
        return React.createElement(tag, { ...rest, 'data-fixture': name, ref: node => { if (node) node.fixtureProps = props; } }, children);
    };
    const components = Object.fromEntries(['Alert', 'Button', 'Card', 'Empty', 'Pagination', 'Select', 'Skeleton', 'Space', 'Table', 'Tag', 'Tooltip']
        .map(name => [name, capture(name, name === 'Button' ? 'button' : 'div')]));
    components.Input = capture('Input', 'input');
    components.Input.Search = capture('Input.Search', 'input');
    components.Typography = { Text: capture('Text', 'span') };
    const icons = { ReloadOutlined: () => null, SearchOutlined: () => null, ToolOutlined: () => null };
    const t = (key, options) => options ? `${key} ${JSON.stringify(options)}` : key;
    const models = loadModule('resourceModels', {});
    const mocks = {
        antd: { ...components },
        '@ant-design/icons': icons,
        '@/lib/api': { apiJson: resolveRequest },
        '@/lib/monitoring': { formatMonitoringTime: value => value == null ? '—' : String(value),
            count: value => Math.max(0, Number(value || 0)) },
        '@/lib/monitoringResources': models,
        'react-i18next': { useTranslation: () => ({ t }) },
    };
    const Page = loadPage('resourcePanel', mocks);
    const act = async action => React.act(async () => { await action(); });
    const flush = () => act(() => new Promise(resolve => setTimeout(resolve, 0)));
    const props = name => Array.from(container.querySelectorAll(`[data-fixture="${name}"]`), node => node.fixtureProps);
    const summaryButton = key => container.querySelector(`[data-resource-summary="${key}"]`);
    const table = () => props('Table').at(-1);
    await act(() => root.render(React.createElement(Page)));
    await flush();
    same(calls.filter(call => call.path === '/api/admin/monitoring/resources').length, 1, 'initial full-provider request');
    same(calls[0].params.get('provider'), 'all', 'initial provider scope');
    same(container.querySelector('[data-resource-summary="NORMAL"]')?.textContent.includes('31'), true, 'normal total');
    same(container.querySelector('[data-resource-summary="UNKNOWN"]')?.textContent.includes('4'), true, 'unknown total');

    await act(() => summaryButton('INVALID').click());
    await flush();
    const invalidRequest = calls.filter(call => call.path === '/api/admin/monitoring/resources').at(-1);
    same(invalidRequest.params.get('linkStatus'), 'INVALID', 'status filter');
    same(invalidRequest.params.get('page'), '1', 'filter resets page');
    same(table().dataSource.length, 3, 'invalid rows');
    same(table().pagination, false, 'pagination uses server response only');

    await act(() => table().rowSelection.onChange(['1', '2'], [recordA, recordB]));
    same(models.resourceRepairKeys(table().dataSource).length, 1, 'duplicate movie keys collapse in the request');
    const bulkButton = props('Button').find(button => String(button.children).includes('monitoring.resources.repairSelected'));
    truth(bulkButton, 'bulk repair button is available');
    await act(() => bulkButton.onClick());
    await flush();
    const post = calls.find(call => call.path === '/api/admin/gying-source/published-resources/repair-by-ids');
    same(post.method, 'POST', 'repair uses POST');
    same(JSON.parse(post.body), ['tv/VPL8'], 'repair sends deduplicated GYING movie keys only');
    truth(calls.some(call => call.path === '/api/admin/gying-source/jobs/fixture-job'), 'repair polls the existing GYING job');
    same(container.querySelector('[data-resource-summary="NORMAL"]')?.textContent.includes('30'), true, 'successful job refreshes status totals');
    same(calls.filter(call => call.path === '/api/admin/monitoring/resources').length >= 3, true, 'successful job reloads the resource page');

    responsePage = fixturePayload(Array.from({ length: 1221 }, (_, index) => fixtureRecord(index + 100, { movieTitle: `Page movie ${index + 1}` })), { total: 1221, pages: 62 });
    activeSummary = { total: 1221, normal: 0, invalid: 1221, suspectedInvalid: 0, unknown: 0 };
    await act(() => props('Pagination').at(-1).onChange(51));
    await flush();
    same(calls.filter(call => call.path === '/api/admin/monitoring/resources').at(-1).params.get('page'), '51', 'pagination loads page beyond the first thousand rows');
    same(table().dataSource[0].movieTitle, 'Page movie 1001', 'server page rows beyond the first thousand replace prior page');
    const search = props('Input.Search').at(-1);
    await act(() => search.onSearch('Page movie 1001'));
    await flush();
    same(calls.filter(call => call.path === '/api/admin/monitoring/resources').at(-1).params.get('keyword'), 'Page movie 1001', 'keyword filter');
    same(calls.filter(call => call.path === '/api/admin/monitoring/resources').at(-1).params.get('page'), '1', 'search resets server page');
    same(table().rowSelection.getCheckboxProps(fixtureRecord(9, { provider: 'BAIDU', gyingMovieKey: 'tv/9' })).disabled, true, 'other provider is not repairable');
    same(table().rowSelection.getCheckboxProps(fixtureRecord(10, { linkStatus: 'NORMAL' })).disabled, true, 'normal link is not repairable');
    same(table().rowSelection.getCheckboxProps(fixtureRecord(11, { linkStatus: 'UNKNOWN' })).disabled, true, 'unknown link is not repairable');

    const actionColumn = () => table().columns.find(column => column.key === 'action');
    const rowButton = actionColumn().render(null, fixtureRecord(12, { gyingMovieKey: 'tv/12' })).props.children;
    holdRepairStart = true;
    await act(() => rowButton.props.onClick());
    await flush();
    truth(props('Alert').some(alert => alert.type === 'info'), 'running repair displays progress');
    same(actionColumn().render(null, fixtureRecord(13, { gyingMovieKey: 'tv/13' })).props.children.props.disabled, true, 'running repair disables other actions');
    releaseRepairStart({ jobId: 'fixture-job', status: 'PENDING' });
    holdRepairStart = false;
    // The row handler's async request continues after the click callback returns.
    await flush();

    failJob = true;
    const failedRowButton = actionColumn().render(null, fixtureRecord(14, { gyingMovieKey: 'tv/14' })).props.children;
    await act(() => failedRowButton.props.onClick());
    await flush();
    truth(props('Alert').some(alert => alert.title === 'monitoring.resources.repairFailed'), 'failed job has a visible error');

    failJob = false;
    failJobLookup = true;
    const recoverableRowButton = actionColumn().render(null, fixtureRecord(15, { gyingMovieKey: 'tv/15' })).props.children;
    await act(() => recoverableRowButton.props.onClick());
    await flush();
    const pendingAlert = props('Alert').find(alert => alert.type === 'info');
    truth(pendingAlert?.action, 'an unread job keeps a status-check action available');
    failJobLookup = false;
    await act(() => pendingAlert.action.props.onClick());
    await flush();
    same(props('Alert').some(alert => alert.type === 'info'), false, 'successful status recheck releases the job lock');

    root.unmount();
    container.remove();
    return { scenarios: ['all-provider summary', 'status-filtered list and full server pagination', 'deduplicated GYING job repair and refresh', 'only invalid QUARK rows are repairable', 'running-job lock and failure feedback', 'retry status checks without resubmitting a running job'] };
}

test('resource monitor and GYING repair UI use mocked APIs only', { timeout: 60000 }, async t => {
    const results = await runOfflineReact(resourceMonitorSuite, {
        resourcePanel: 'src/components/admin/MonitoringResources.tsx',
        resourceModels: 'src/lib/monitoringResources.ts',
    });
    assert.equal(results.scenarios.length, 6);
    for (const scenario of results.scenarios) await t.test(scenario, () => assert.ok(true));
});
