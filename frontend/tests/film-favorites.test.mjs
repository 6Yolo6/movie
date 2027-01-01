import assert from 'node:assert/strict';
import test from 'node:test';
import { runOfflineReact } from './helpers/offline-react.mjs';

async function favoritesSuite({ React, createRoot, loadModule }) {
    const calls = [], messages = [];
    let account = 1;
    const message = { success: key => messages.push(key), error: key => messages.push(key) };
    const { default: FilmFavorites, SaveFilm } = loadModule('favorites', {
        '@/lib/api': {
            // Allow late replies after abort, as when the body was already received.
            apiJson: (url, options) => new Promise((resolve, reject) => calls.push({ url, options, resolve, reject })),
        },
        '@/store/authStore': { useAuthStore: () => ({ user: { id: account }, token: 'account-' + account }) },
        'react-i18next': { useTranslation: () => ({ t: (key, values) => values?.title || key }) },
        antd: { App: { useApp: () => ({ message }) }, Button: 'button' },
        '@ant-design/icons': { HeartFilled: () => null, HeartOutlined: () => null, LoadingOutlined: () => null },
        './MovieCard.module.css': {},
    });
    const container = document.createElement('div');
    document.body.append(container);
    const root = createRoot(container);
    const act = action => React.act(async () => { action(); });
    const show = ids => act(() => root.render(React.createElement(FilmFavorites, { ids },
        ids.map((id, index) => React.createElement(SaveFilm, { key: index, id, title: id }))
    )));
    const buttons = id => [...container.querySelectorAll('button[aria-pressed]')].filter(button => button.title === id);
    const pressed = id => buttons(id).map(button => button.getAttribute('aria-pressed'));
    const same = (actual, expected, label) => {
        if (JSON.stringify(actual) !== JSON.stringify(expected)) {
            throw new Error(label + ': expected ' + JSON.stringify(expected) + ', got ' + JSON.stringify(actual));
        }
    };
    const selection = ids => {
        const call = calls.at(-1);
        same([call.url, call.options.method, JSON.parse(call.options.body)], ['/api/favorites/selected', 'POST', ids], 'selection batch');
        return call;
    };
    const toggle = (id, desired) => {
        const call = calls.at(-1);
        const url = new URL(call.url, 'https://fixture.invalid');
        same([url.pathname, call.options.method, url.searchParams.get('movieId'), url.searchParams.get('favorited')],
            ['/api/favorites/toggle', 'POST', id, String(desired)], 'write target');
        return call;
    };
    const reply = (call, result) => act(() => call.resolve(result));
    const fail = call => act(() => call.reject(new Error('offline')));
    const id = 'film,1&2';
    const firstPage = Array.from({ length: 100 }, (_, i) => 'movie-' + i);
    await show([id, id, ...firstPage]);
    await reply(selection([id, ...firstPage.slice(0, 99)]), [firstPage[0]]);
    await reply(selection([firstPage[99]]), []);
    same(calls.length, 2, '101 distinct films require two reads');
    await show([id, 'other', firstPage[0]]);
    const obsolete = selection(['other']);
    await show([id, 'other', id, 'new']);
    same(obsolete.options.signal.aborted, true, 'page change cancels the obsolete batch');
    await reply(selection(['other', 'new']), ['new']);
    await reply(obsolete, ['other']);
    same(pressed('other'), ['false'], 'late reply cannot overwrite current page');
    same(pressed('new'), ['true'], 'new selection');

    const before = calls.length;
    await act(() => buttons(id).forEach(button => button.click()));
    same(calls.length, before + 1, 'two clicks in one event turn issue one write');
    same(buttons(id).map(button => button.getAttribute('aria-busy')), ['true', 'true'], 'both copies pending');
    await fail(toggle(id, true));
    same(pressed(id), [], 'unconfirmed write hides both actions until rechecked');
    await fail(selection([id]));
    await act(() => container.querySelector('[role="status"] button').click());
    await reply(selection([id]), [id]);
    same(pressed(id), ['true', 'true'], 'retry accepts a write that reached the server');
    await act(() => buttons(id)[0].click());
    await reply(toggle(id, false), { favorited: false });
    same(pressed(id), ['false', 'false'], 'both copies update after removal');

    await act(() => buttons(id)[0].click());
    const oldWrite = toggle(id, true);
    await show([id, 'next']);
    const oldRead = selection(['next']);
    account = 2;
    await show([id, 'next']);
    same([oldWrite.options.signal.aborted, oldRead.options.signal.aborted], [true, true], 'account change cancels both operations');
    same(pressed(id), [], 'old account selection discarded');
    await reply(selection([id, 'next']), []);
    await reply(oldRead, ['next']);
    await reply(oldWrite, { favorited: true });
    same([pressed(id), pressed('next')], [['false'], ['false']], 'late replies cannot change the new account');
    await act(() => root.unmount());
    container.remove();
    return messages;
}

test('film selections batch across pages, reconcile repeated writes and isolate accounts', { timeout: 60000 }, async () => {
    const messages = await runOfflineReact(favoritesSuite, { favorites: 'src/components/FilmFavorites.tsx' });
    assert.deepEqual(messages, ['operationFailed', 'favoriteRemoved'], 'only current writes may notify the user');
});
