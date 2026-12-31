import assert from 'node:assert/strict';
import test from 'node:test';
import { runOfflineReact } from './helpers/offline-react.mjs';

async function suite({ React, createRoot, loadPage }) {
    const capture = name => function Fixture(props) {
        return React.createElement('div', {
            'data-fixture': name, ref: node => { if (node) node.fixtureProps = props; },
        }, props.title, props.description, props.children);
    };
    const calls = [], notices = [];
    const profile = { enabled: true, provider: 'OPENAI', baseUrl: 'https://primary.example/v1', model: 'primary-model',
        structuredMode: 'JSON_SCHEMA', apiFormat: 'RESPONSES', apiKeyConfigured: true, overridden: true,
        fallbacks: [{ id: 'saved-backup', label: '备用测试站', enabled: false, baseUrl: 'https://backup.example/v1',
            model: 'backup-model', apiFormat: 'CHAT_COMPLETIONS', apiKeyConfigured: true }] };
    let settings = { version: 18, persistent: true, agentAppliedVersion: 18, agentSynchronized: true,
        profiles: Object.fromEntries(['directory', 'chat', 'research', 'embedding'].map(role => [role, { ...profile }])) };
    let edited = { ...profile }, nextStatus = 200, resolveProbe = null, holdProbe = false;
    const form = { resetFields() {}, setFieldsValue: values => { edited = { ...edited, ...values }; },
        getFieldValue: () => 'saved-backup' };
    const Form = capture('Form'); Form.useForm = () => [form]; Form.Item = capture('Item');
    Form.List = function FixtureList(props) {
        return React.createElement('div', null, props.children([{ key: 0, name: 0 }], { add() {}, remove() {}, move() {} }));
    };
    const Input = capture('Input'); Input.Password = capture('Password');
    const notification = { error: value => notices.push(value), success: value => notices.push(value) };
    const mocks = {
        'next/link': capture('Link'),
        antd: { Alert: capture('Alert'), App: { useApp: () => ({ message: notification }) }, Button: capture('Button'),
            Card: capture('Card'), Checkbox: capture('Checkbox'), Form, Input, Select: capture('Select'), Space: capture('Space'),
            Spin: capture('Spin'), Switch: capture('Switch'), Tabs: capture('Tabs'), Tag: capture('Tag'),
            Typography: { Title: capture('Title'), Paragraph: capture('Paragraph'), Text: capture('Text') } },
        '@/store/authStore': { useAuthStore: () => ({ user: { role: 'ADMIN' }, token: 'fixture-admin' }) },
        '@/lib/api': { api: async (path, options) => {
            calls.push({ path, options });
            if (options.method === 'PUT') {
                settings = { ...settings, version: settings.version + 1 }; return { ok: true, json: async () => settings };
            }
            if (options.method !== 'POST') return { ok: true, json: async () => settings };
            const input = JSON.parse(options.body);
            if (holdProbe) await new Promise(resolve => { resolveProbe = resolve; });
            return { ok: nextStatus === 200, status: nextStatus, json: async () => ({ data: {
                ok: !input.siteId, testedAt: '2026-12-08T00:00:00Z', ...input,
                label: input.siteId ? '备用测试站' : '主站', host: input.siteId ? 'backup.example' : 'primary.example',
                model: input.siteId ? 'backup-model' : 'primary-model', httpStatus: input.siteId ? 403 : 200,
                apiFormat: input.siteId ? 'CHAT_COMPLETIONS' : 'RESPONSES', elapsedMs: 1250,
                message: input.siteId ? '该站点返回 HTTP 403；请核对站点权限、密钥和模型授权。' : '基本请求测试通过',
                errorCode: input.siteId ? 'MODEL_HTTP_ERROR' : null,
                answer: input.siteId ? null : '323', dimensions: input.role === 'embedding' ? 1024 : null,
            } }) };
        } },
    };
    const Page = loadPage('aiModels', mocks);
    const container = document.createElement('div'); document.body.append(container); const root = createRoot(container);
    const act = async callback => React.act(async () => { await callback(); });
    const all = name => [...container.querySelectorAll(`[data-fixture="${name}"]`)].map(node => node.fixtureProps);
    const button = label => all('Button').find(props => (Array.isArray(props.children) ? props.children.join('') : props.children) === label);
    const consent = () => all('Checkbox').find(props => props.checked !== undefined);
    const posts = () => calls.filter(call => call.options.method === 'POST');
    await act(() => root.render(React.createElement(Page)));
    if (!button('测试主站')?.disabled || !button('测试备用测试站')) throw new Error('Consent gate or saved site tests missing');
    await act(() => button('测试主站').onClick());
    if (posts().length) throw new Error('Probe sent without separate consent');
    edited = { ...profile, baseUrl: 'https://unsaved.example/v1', model: 'unsaved-model', apiKey: 'unsaved-secret' };
    await act(() => consent().onChange({ target: { checked: true } }));
    holdProbe = true;
    const capturedButton = button('测试主站');
    await act(() => capturedButton.onClick());
    if (!button('测试备用测试站').disabled || !button('刷新配置及状态').disabled || !all('Form')[0].disabled)
        throw new Error('Busy controls are not disabled');
    await act(() => capturedButton.onClick());
    if (posts().length !== 1) throw new Error('Duplicate concurrent probe was sent');
    await act(() => { holdProbe = false; resolveProbe(); });
    const primary = posts()[0]; const input = JSON.parse(primary.options.body);
    if (input.role !== 'directory' || input.version !== 18 || input.siteId !== '' || !input.externalConsent)
        throw new Error('Saved identity/version missing');
    if (Object.keys(input).sort().join(',') !== 'externalConsent,role,siteId,version' || primary.options.body.includes('unsaved'))
        throw new Error('Probe includes unsaved values or credentials');
    if (primary.path !== '/api/admin/ai-models/test' || primary.options.headers.Authorization !== 'Bearer fixture-admin')
        throw new Error('Authenticated probe missing');
    if (!container.textContent.includes('测试通过') || !container.textContent.includes('上游 HTTP：200')
        || !container.textContent.includes('1.25 秒') || !container.textContent.includes('校验结果：323'))
        throw new Error('Verified result not displayed');
    await act(() => button('测试备用测试站').onClick());
    if (JSON.parse(posts()[1].options.body).siteId !== 'saved-backup') throw new Error('Saved backup identity not used');
    if (!container.textContent.includes('MODEL_HTTP_ERROR') || !container.textContent.includes('上游 HTTP：403')
        || !container.textContent.includes('backup-model')) throw new Error('Provider failure/model missing');
    await act(() => all('Tabs')[0].onChange('embedding'));
    if (consent().checked || button('测试备用测试站') || container.textContent.includes('MODEL_HTTP_ERROR'))
        throw new Error('Role change retained stale results/consent or embedding backup');
    await act(() => consent().onChange({ target: { checked: true } }));
    await act(() => button('测试主站').onClick());
    if (!container.textContent.includes('向量维度：1024（未写入索引）')) throw new Error('Embedding dimensions missing');
    await act(() => all('Form')[0].onFinish(edited));
    if (container.textContent.includes('向量维度：1024') || consent().checked) throw new Error('Save retained old-version result');
    await act(() => consent().onChange({ target: { checked: true } }));
    nextStatus = 429; await act(() => button('测试主站').onClick());
    if (!container.textContent.includes('请求过于频繁')) throw new Error('Rate limit failure hidden');
    nextStatus = 409; await act(() => button('测试主站').onClick());
    if (!container.textContent.includes('请刷新后测试') || !button('测试主站').disabled) throw new Error('Stale version not blocked');
    await act(() => root.unmount()); container.remove();
    return { savedOnly: true, consent: true, serialized: true, primaryAndBackup: true, safeErrors: true,
        versionAndRoleCleared: true, embedding: true };
}

test('model request tests use saved identities, separate consent, safe results and stale-version protection', async () => {
    assert.deepEqual(await runOfflineReact(suite, { aiModels: 'src/app/admin/ai-models/page.tsx' }), {
        savedOnly: true, consent: true, serialized: true, primaryAndBackup: true, safeErrors: true,
        versionAndRoleCleared: true, embedding: true,
    });
});
