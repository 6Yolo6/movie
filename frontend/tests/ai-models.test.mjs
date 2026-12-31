import assert from 'node:assert/strict';
import test from 'node:test';
import { runOfflineReact } from './helpers/offline-react.mjs';

async function suite({ React, createRoot, loadPage }) {
    const capture = name => function Fixture(props) {
        return React.createElement('div', {
            'data-fixture': name, ref: node => { if (node) node.fixtureProps = props; },
        }, props.children);
    };
    const calls = [], notices = [], clears = [];
    const profile = { enabled: true, provider: 'OLLAMA', baseUrl: 'http://127.0.0.1:21434', model: 'fixture-model', structuredMode: 'JSON_SCHEMA', apiKeyConfigured: true, overridden: false };
    let current = { version: 0, persistent: true, agentAppliedVersion: 0, profiles: Object.fromEntries(['directory', 'chat', 'research', 'embedding'].map(role => [role, { ...profile }])) };
    const form = { resetFields() {}, setFieldsValue: values => clears.push(values), getFieldValue: () => 'backup-one' };
    const Form = capture('Form'); Form.useForm = () => [form]; Form.Item = capture('Item');
    Form.List = function FixtureList(props) {
        return React.createElement('div', { 'data-fixture': 'List' }, props.children([{ key: 0, name: 0 }], { add() {}, remove() {}, move() {} }));
    };
    const Input = capture('Input'); Input.Password = capture('Password');
    const notification = { error: value => notices.push(value), success: value => notices.push(value) };
    let role = 'ADMIN';
    const mocks = {
        'next/link': capture('Link'),
        antd: { Alert: capture('Alert'), App: { useApp: () => ({ message: notification }) }, Button: capture('Button'), Card: capture('Card'),
            Checkbox: capture('Checkbox'), Form, Input, Select: capture('Select'), Space: capture('Space'), Spin: capture('Spin'), Switch: capture('Switch'), Tabs: capture('Tabs'), Tag: capture('Tag'),
            Typography: { Title: capture('Title'), Paragraph: capture('Paragraph'), Text: capture('Text') } },
        '@/store/authStore': { useAuthStore: () => ({ user: { role }, token: 'fixture-admin' }) },
        '@/lib/api': { api: async (path, options) => {
            calls.push({ path, options });
            if (options.method === 'PUT') { const input = JSON.parse(options.body); current = { ...current, version: current.version + 1, agentAppliedVersion: current.version + 1 }; current.profiles[input.role] = { ...profile, ...input.profile, apiKey: undefined, overridden: true }; }
            return { ok: true, json: async () => current };
        } },
    };
    const Page = loadPage('aiModels', mocks);
    const container = document.createElement('div'); document.body.append(container); const root = createRoot(container);
    const act = async callback => React.act(async () => { await callback(); });
    const props = name => container.querySelector(`[data-fixture="${name}"]`).fixtureProps;
    await act(() => root.render(React.createElement(Page)));
    if (calls.length !== 1 || calls[0].options.headers.Authorization !== 'Bearer fixture-admin') throw new Error('Authenticated read missing');
    if (props('Password').value) throw new Error('Existing API key echoed');
    if (!container.textContent.includes('添加备用站点')) throw new Error('Fallback editor missing');
    const modelItem = [...container.querySelectorAll('[data-fixture="Item"]')].map(node => node.fixtureProps)
        .find(item => Array.isArray(item.name) && item.name[1] === 'model');
    if (!modelItem || modelItem.rules.some(rule => rule.required)) throw new Error('Optional backup model editor missing');
    await act(() => props('Form').onFinish({ ...profile, apiKey: 'fixture-private-key', externalConsent: true,
        fallbacks: [{ id: 'backup-one', label: '备用', baseUrl: 'https://backup.example/v1', model: 'vendor/backup-model', enabled: true, apiKey: 'backup-secret' }] }));
    const saved = JSON.parse(calls.find(call => call.options.method === 'PUT').options.body);
    if (saved.role !== 'directory' || saved.version !== 0 || !saved.externalConsent) throw new Error('Role/version/consent missing');
    if (!clears.some(value => value.apiKey === '' && value.clearApiKey === false)) throw new Error('Secret input not cleared');
    if (saved.profile.fallbacks[0].id !== 'backup-one' || !clears.some(value => value.fallbacks?.[0]?.apiKey === '')) throw new Error('Fallback identity/secret handling missing');
    if (saved.profile.fallbacks[0].model !== 'vendor/backup-model' || !clears.some(value => value.fallbacks?.[0]?.model === 'vendor/backup-model')) throw new Error('Backup model not preserved');
    await act(() => props('Tabs').onChange('embedding'));
    if (container.querySelector('[data-fixture="List"]')) throw new Error('Embedding must not offer cross-site switching');
    if (!container.textContent.includes('固定向量模型版本')) {
        const items = [...container.querySelectorAll('[data-fixture="Item"]')].map(node => node.fixtureProps);
        if (!items.some(item => item.name === 'revision')) throw new Error('Embedding revision missing');
    }
    await act(() => root.unmount());
    role = 'USER'; const unauthorized = createRoot(container); calls.length = 0;
    await act(() => unauthorized.render(React.createElement(Page)));
    if (calls.length !== 0 || container.querySelector('[data-fixture="Form"]')) throw new Error('Non-admin can configure');
    await act(() => unauthorized.unmount()); container.remove();
    return { authenticated: true, savedByRole: true, secretCleared: true, revision: true, nonAdminDenied: true };
}

test('admin model editor saves by role, clears write-only secrets and excludes non-admins', async () => {
    assert.deepEqual(await runOfflineReact(suite, { aiModels: 'src/app/admin/ai-models/page.tsx' }),
        { authenticated: true, savedByRole: true, secretCleared: true, revision: true, nonAdminDenied: true });
});
