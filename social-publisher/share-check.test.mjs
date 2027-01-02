import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { verifyPublicationShare } from './share-check.mjs';

const quark = { provider: 'QUARK', resource_url: 'https://pan.quark.cn/s/Sample_1' };
const token = { code: 0, data: { stoken: 'sample+/=' } };
const page = (list, total = list.length) => ({ code: 0, data: { list }, metadata: { _total: total } });
const folder = { dir: true, file_type: 0, fid: 'sub', file_name: 'movie.mp4', size: '1234' };
const movie = { fid: 'film', file_type: 1, file_name: 'sample.MKV', size: '23456789' };
const poster = { fid: 'image', file_type: 1, file_name: 'poster.jpg', size: 6501 };

function responses(...items) {
  const calls = [];
  async function request(url, options) {
    calls.push({ url: new URL(url), options });
    const result = items.shift();
    if (result instanceof Error) throw result;
    if (result instanceof Response) return result;
    return Response.json(result);
  }
  return { calls, request };
}

test('a working token, a nested empty folder, a cover and a zero-byte video cannot authorize a post', async () => {
  for (const files of [[], [poster], [{ ...movie, size: 0 }], [{ ...poster, file_name: 'clip.mp4.jpg' }]]) {
    const mock = responses(token, page([folder]), page(files, files.length ? 17 : 0));
    assert.equal(await verifyPublicationShare(quark, mock), 'UNAVAILABLE');
    assert.deepEqual(mock.calls.slice(1).map(r => r.url.searchParams.get('pdir_fid')), ['0', 'sub']);
  }
  assert.equal(await verifyPublicationShare(quark, responses({ code: 1, message: '分享已取消' })), 'UNAVAILABLE');
});

test('explicitly revoked Quark shares can be skipped, but a service error or a bad token cannot', async () => {
  const rejected = (code, message) => responses(Response.json({ code, message }, { status: 400 }));
  assert.equal(await verifyPublicationShare(quark, rejected(123, '分享已失效')), 'UNAVAILABLE');
  assert.equal(await verifyPublicationShare(quark, rejected(14001, '链接已失效')), 'INDETERMINATE');
  assert.equal(await verifyPublicationShare(quark, rejected(123, 'stoken 已过期')), 'INDETERMINATE');
  assert.equal(await verifyPublicationShare(quark, rejected(0, '分享已取消')), 'INDETERMINATE');
});

test('only a regular, unrestricted video with a valid file size can qualify a share', async () => {
  for (const change of [{ ban: true }, { status: 0 }, { forbidden: 1 }, { trashed: true }, { size: true },
    { size: '1.2' }, { file_type: undefined }, { file_type: 9 }, { fid: ' ' }, { file_name: ['movie.mp4'] }]) {
    assert.equal(await verifyPublicationShare(quark, responses(token, page([{ ...movie, ...change }]))), 'INDETERMINATE');
  }
  const mixed = responses(token, page([{ ...movie, ban: true }, { ...movie, fid: 'other', status: 1, ban: false }]));
  assert.equal(await verifyPublicationShare(quark, mixed), 'AVAILABLE');
});

test('each check opens a fresh anonymous listing and reads real videos in child folders', async () => {
  const mock = responses(token, page([folder]), page([movie]), token, page([]));
  const row = { ...quark, resource_code: 'abcd' };
  assert.equal(await verifyPublicationShare(row, mock), 'AVAILABLE');
  assert.equal(await verifyPublicationShare(row, mock), 'UNAVAILABLE');
  assert.deepEqual(JSON.parse(mock.calls[0].options.body), { pwd_id: 'Sample_1', passcode: 'abcd' });
  assert.equal(mock.calls[1].url.searchParams.get('stoken'), token.data.stoken);
  assert.equal(mock.calls.length, 5);
  for (const { url, options } of mock.calls) {
    assert.equal(url.origin, 'https://drive-pc.quark.cn');
    assert.equal(options.headers.cookie, undefined);
    assert.equal(options.redirect, 'error');
    assert.equal(options.cache, 'no-store');
  }
});

test('the embedded code wins, opaque IDs keep their case and a later page can contain the video', async () => {
  const mock = responses(token, page([poster], 72), page([movie], 72));
  const row = { ...quark, resource_url: quark.resource_url + '?pwd=Ab12#sub', resource_code: 'abcd' };
  assert.equal(await verifyPublicationShare(row, mock), 'AVAILABLE');
  assert.equal(JSON.parse(mock.calls[0].options.body).passcode, 'Ab12');
  assert.equal(mock.calls[2].url.searchParams.get('_page'), '2');
  assert.equal(mock.calls[2].url.searchParams.get('pwd_id'), 'Sample_1');
});

test('directory cycles cannot exhaust the request budget, and too-deep results remain unconfirmed', async () => {
  const cycle = responses(token, page([folder]), page([folder]));
  assert.equal(await verifyPublicationShare(quark, cycle), 'UNAVAILABLE');
  assert.equal(cycle.calls.length, 3);
  const deep = responses(token, ...Array.from({ length: 10 }, (_, i) => page([{ ...folder, fid: 'id' + i }])));
  assert.equal(await verifyPublicationShare(quark, deep), 'INDETERMINATE');
  assert.ok(deep.calls.length < 11);
  const wide = responses(token, ...Array(20).fill(page([poster], 1000)));
  assert.equal(await verifyPublicationShare(quark, wide), 'INDETERMINATE');
  assert.equal(wide.calls.length, 13);
});

test('timeouts, throttling, missing extraction grants and unexpected response shapes fail closed', async () => {
  for (const mock of [responses(new Response('{}', { status: 429 })), responses(new Error('private share')),
    responses({ code: 14001 }), responses({ code: 0, data: {} }), responses(token, { code: 0, data: {} }),
    responses(token, page([{ ...movie, fid: '' }])), responses(token, page([{ ...movie, size: undefined }]))]) {
    assert.equal(await verifyPublicationShare(quark, mock), 'INDETERMINATE');
  }
  const slow = responses(token, page([movie]));
  const status = await verifyPublicationShare(quark, { timeoutMs: 1, async request(url, options) {
    await new Promise(resolve => setTimeout(resolve, 12));
    return slow.request(url, options);
  } });
  assert.equal(status, 'INDETERMINATE');
  assert.equal(slow.calls.length, 1);
});

test('unsupported providers, forged origins, extra paths and conflicting codes never reach the network', async () => {
  const mock = responses();
  for (const resource_url of ['https://pan.quark.cn.example.invalid/s/film', 'https://other@pan.quark.cn/s/film',
    quark.resource_url + '/extra', quark.resource_url + '?pwd=abcd&pwd=efgh', 'https://pan.baidu.com/s/film']) {
    assert.equal(await verifyPublicationShare({ ...quark, resource_url }, mock), 'INDETERMINATE');
  }
  assert.equal(await verifyPublicationShare({ ...quark, provider: 'OTHER' }, mock), 'INDETERMINATE');
  assert.equal(mock.calls.length, 0);
});

test('Baidu uses only the share grant, walks the public directory and treats an ambiguous response as unknown', async () => {
  const row = { provider: 'BAIDU', resource_url: 'https://pan.baidu.com/s/1Demo?pwd=abcd' };
  const grant = { errno: 0, randsk: 'grant%2F' };
  const mock = responses(grant, { errno: 0, list: [{ isdir: '1', path: '/folder' }] },
    { errno: 0, list: [{ isdir: '0', fs_id: 11, server_filename: 'film.mp4', size: 23456789 }] });
  assert.equal(await verifyPublicationShare(row, mock), 'AVAILABLE');
  assert.equal(mock.calls[0].options.body.get('pwd'), 'abcd');
  assert.equal(mock.calls[0].url.searchParams.get('surl'), 'Demo');
  assert.equal(mock.calls[1].options.headers.cookie, 'BDCLND=grant%2F');
  assert.equal(mock.calls[2].url.searchParams.get('dir'), '/folder');
  for (const errno of [-21, -7, 115]) {
    assert.equal(await verifyPublicationShare(row, responses(grant, { errno })), 'INDETERMINATE');
  }
  assert.equal(await verifyPublicationShare(row, responses({ errno: -8 })), 'UNAVAILABLE');
  assert.equal(await verifyPublicationShare(row, responses(grant, { errno: -10 })), 'UNAVAILABLE');
  assert.equal(await verifyPublicationShare(row, responses(grant, { errno: 0, list: [] })), 'UNAVAILABLE');
});

test('ambiguous codes and a Baidu path pointing at a different short ID are rejected locally', async () => {
  const mock = responses();
  for (const [provider, resource_url] of [
    ['BAIDU', 'https://pan.baidu.com/s/Demo?pwd=abcd'],
    ['BAIDU', 'https://pan.baidu.com/s/1?pwd=abcd'],
    ['XUNLEI', 'https://pan.xunlei.com/s/Demo?pwd=abcd&pwd=efgh'],
    ['QUARK', 'https://pan.quark.cn/s/Demo?pwd=bad'],
  ]) {
    const row = { id: 42, movie_id: 'sample', provider, resource_url };
    assert.equal(await verifyPublicationShare(row, { ...mock, internalToken: 'fixture' }), 'INDETERMINATE');
  }
  assert.equal(mock.calls.length, 0);
});

test('Xunlei uses the stored resource ID even for a post log, and refuses stale or unbound checks', async () => {
  const row = { id: 99, resource_link_id: 16, movie_id: 'film', provider: 'XUNLEI',
    resource_url: 'https://pan.xunlei.com/s/Example?pwd=code' };
  const data = { resourceId: 16, movieId: 'film', provider: 'XUNLEI',
    urlHash: createHash('sha256').update(row.resource_url).digest('hex'), status: 'AVAILABLE' };
  const mock = responses({ code: 'OK', data }, { code: 'OK', data: { ...data, urlHash: 'changed' } },
    { code: 'OK', data: { ...data, resourceId: 99 } }, { code: 'OK', data: { ...data, status: 'UNAVAILABLE' } });
  const settings = { ...mock, internalToken: 'fixture' };
  assert.equal(await verifyPublicationShare(row, settings), 'AVAILABLE');
  assert.equal(await verifyPublicationShare(row, settings), 'INDETERMINATE');
  assert.equal(await verifyPublicationShare(row, settings), 'INDETERMINATE');
  assert.equal(await verifyPublicationShare({ ...row, id: 16, resource_link_id: undefined }, settings), 'UNAVAILABLE');
  for (const { url, options } of mock.calls) {
    assert.equal(url.href, 'http://backend:8880/api/internal/resource-hub/resources/16/check-xunlei');
    assert.equal(options.headers['X-Internal-Token'], 'fixture');
    assert.equal(options.body, undefined);
    assert.equal(options.redirect, 'error');
  }
});
