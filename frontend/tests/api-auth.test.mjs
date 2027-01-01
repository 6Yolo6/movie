import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { runInNewContext } from 'node:vm';
import ts from 'typescript';

const source = readFileSync(new URL('../src/lib/api.ts', import.meta.url), 'utf8');
const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020 },
});

function authFixture({ storageUnavailable = false } = {}) {
    const events = [];
    const location = { pathname: '/favorites', search: '?page=2' };
    const storage = new Map();
    const persist = token => storage.set('auth-storage', JSON.stringify({ state: { token } }));
    const window = {
        localStorage: {
            getItem(key) {
                if (storageUnavailable) throw new Error('Storage disabled');
                return storage.get(key);
            },
            removeItem(key) {
                if (storageUnavailable) throw new Error('Storage disabled');
                storage.delete(key);
            },
        },
        dispatchEvent: event => events.push(event.type), location,
    };
    const client = {};
    let respond;
    const fetch = () => new Promise(resolve => { respond = resolve; });
    runInNewContext(outputText, { exports: client, process: { env: {} }, Headers, Event, fetch, window });
    let current = 'account-a';
    persist(current);
    client.registerAuthTokenGetter(() => current);
    return {
        client, persist, events, location,
        switchLogin(token) { current = token; persist(token); },
        finish(response) { respond(response); },
        login() {
            const raw = storage.get('auth-storage');
            return raw ? JSON.parse(raw).state.token : null;
        },
    };
}

async function unauthorized({ switched = false, otherTab = false, cancelled = false, storageUnavailable = false } = {}) {
    const fixture = authFixture({ storageUnavailable });
    const { client, events, location } = fixture;
    const controller = new AbortController();
    const request = client.api('/api/favorites/mine', { signal: controller.signal });
    if (switched) fixture.switchLogin('account-b');
    if (otherTab) fixture.persist('account-b');
    if (cancelled) controller.abort();
    fixture.finish(new Response(null, { status: 401 }));
    assert.equal((await request).status, 401);
    return { login: fixture.login(), events, redirect: location.href };
}

test('profile and device responses must still own the current login before changing it', () => {
    const fixture = authFixture();
    const matches = fixture.client.isCurrentAuthToken;
    assert.equal(matches('account-a'), true);
    fixture.persist('account-b');
    assert.equal(matches('account-a'), false);
    assert.equal(matches('account-b'), false);
    fixture.switchLogin('account-b');
    assert.equal(matches('account-a'), false);
    assert.equal(matches('account-b'), true);
    fixture.persist(null);
    assert.equal(matches('account-b'), false);
});

test('blocked storage leaves the in-memory login in charge, including 401 reauthentication', async () => {
    const fixture = authFixture({ storageUnavailable: true });
    assert.equal(fixture.client.isCurrentAuthToken('account-a'), true);
    fixture.switchLogin('account-b');
    assert.equal(fixture.client.isCurrentAuthToken('account-a'), false);
    assert.equal(fixture.client.isCurrentAuthToken('account-b'), true);
    const result = await unauthorized({ storageUnavailable: true });
    assert.deepEqual(result.events, ['auth:unauthorized']);
    assert.equal(result.redirect, '/login?redirect=%2Ffavorites%3Fpage%3D2');
});

test('late 401 preserves a new login in this tab or another tab', async () => {
    const expected = { login: 'account-b', events: [], redirect: undefined };
    assert.deepEqual(await unauthorized({ switched: true }), expected);
    assert.deepEqual(await unauthorized({ otherTab: true }), expected);
});

test('only a live request for the active login can sign out and redirect', async () => {
    assert.deepEqual(await unauthorized({ cancelled: true }), { login: 'account-a', events: [], redirect: undefined });
    assert.deepEqual(await unauthorized(), {
        login: null, events: ['auth:unauthorized'], redirect: '/login?redirect=%2Ffavorites%3Fpage%3D2',
    });
});
