import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import test from 'node:test';
import { createPublishTaskRunner, ownedWeiboMarker, publicationSql as sql } from './publish-task.mjs';
import { WeiboAuthenticationError, WeiboSecurityError } from './weibo-web.mjs';

const result = { platform: 'WEIBO', externalUrl: 'https://example.test/posted/1' };
const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done; }); return { promise, resolve }; };

function database(status = 'PENDING') {
  const db = { row: { id: 1, platform: 'WEIBO', status, external_url: null, error_message: null },
    history: [], before: () => {}, after: () => {} };
  db.query = async (query, params) => {
    db.history.push({ query, params });
    db.before(query, params);
    let changed = 0;
    const row = db.row;
    if (query === sql.state) return [row ? [{ ...row }] : []];
    if (query === sql.claim && row && ['PENDING', 'PREPARE_FAILED'].includes(row.status)) {
      const marker = String(row.error_message || '').startsWith(ownedWeiboMarker) ? ownedWeiboMarker : null;
      row.status = 'PREPARING'; row.error_message = marker; changed = 1;
    } else if (query === (row?.platform === 'TIEBA' ? sql.startTieba : sql.start) && row?.status === 'PREPARING') {
      row.status = 'PUBLISHING'; changed = 1;
    } else if (query === sql.posted && row?.status === 'PUBLISHING') {
      row.status = 'POSTED'; row.external_url = params[0]; row.error_message = null; changed = 1;
    } else if (query === sql.prepareFailed && row?.status === 'PREPARING') {
      const marker = String(row.error_message || '').startsWith(ownedWeiboMarker) ? ownedWeiboMarker : '';
      row.status = 'PREPARE_FAILED'; row.error_message = marker + params[0]; changed = 1;
    } else if (query === sql.authenticationRejected && row?.platform === 'WEIBO'
        && row.status === 'PUBLISHING' && row.external_url === null) {
      const marker = String(row.error_message || '').startsWith(ownedWeiboMarker) ? ownedWeiboMarker : '';
      row.status = 'PREPARE_FAILED'; row.error_message = marker + params[0]; changed = 1;
    } else if (query === sql.unknown && ['PREPARING', 'PUBLISHING'].includes(row?.status)) {
      const marker = String(row.error_message || '').startsWith(ownedWeiboMarker) ? ownedWeiboMarker : '';
      row.status = 'UNKNOWN'; row.error_message = marker + params[0]; row.external_url = params[1] || row.external_url; changed = 1;
    }
    db.after(query, params);
    return [{ affectedRows: changed }];
  };
  db.execute = db.query;
  return db;
}

const successfulWork = async (_id, beforeSend) => { await beforeSend(); return result; };

test('forty independent runner instances share one durable claim and one submission', async () => {
  const db = database(), release = deferred(), entered = deferred();
  let submissions = 0;
  const work = async (id, beforeSend) => {
    entered.resolve(); await release.promise;
    assert.equal(id, 1); await beforeSend();
    assert.equal(db.row.status, 'PUBLISHING'); submissions++;
    return result;
  };
  const owner = createPublishTaskRunner({ db, work })(1);
  await entered.promise;
  const duplicates = await Promise.all(Array.from({ length: 39 }, () => createPublishTaskRunner({ db, work })(1)));
  assert.ok(duplicates.every(value => value.blocked && value.status === 'PREPARING' && value.reused));
  release.resolve();
  assert.equal((await owner).status, 'POSTED');
  assert.equal(submissions, 1);
  assert.equal(db.row.status, 'POSTED');
  const replay = await createPublishTaskRunner({ db, work })(1);
  assert.equal(replay.status, 'POSTED'); assert.equal(replay.externalUrl, result.externalUrl);
  assert.equal(replay.reused, true); assert.equal(submissions, 1);
});

test('only failures before the submission boundary become safely retryable', async () => {
  const db = database();
  const failed = await createPublishTaskRunner({ db, work: async () => { throw new Error('Missing poster'); } })(1);
  assert.equal(failed.status, 'PREPARE_FAILED'); assert.equal(failed.retryable, true);
  assert.ok(!db.history.some(entry => entry.query === sql.start));
  assert.equal((await createPublishTaskRunner({ db, work: successfulWork })(1)).status, 'POSTED');
});

test('an accepted request followed by a timeout stays UNKNOWN and cannot be replayed', async () => {
  const db = database(); let submissions = 0;
  const publish = createPublishTaskRunner({ db, work: async (_id, beforeSend) => {
    await beforeSend(); submissions++;
    throw new Error('Timeout after acceptance; fixture-cookie-value must not be persisted');
  } });
  const failed = await publish(1);
  assert.equal(failed.status, 'UNKNOWN'); assert.equal(failed.retryable, false);
  assert.ok(!db.row.error_message.includes('fixture-cookie-value'));
  assert.equal((await publish(1)).blocked, true); assert.equal(submissions, 1);
});

test('owned Weibo marker survives retries and UNKNOWN while ordinary rows stay unmarked', async () => {
  assert.match(sql.unknown, /error_message = CONCAT\(CASE WHEN LEFT\(error_message, 21\)/);

  const owned = database();
  owned.row.error_message = ownedWeiboMarker;
  const unknown = await createPublishTaskRunner({ db: owned, work: async (_, beforeSend) => {
    await beforeSend(); throw new Error('receipt was not confirmed');
  } })(1);
  assert.equal(unknown.status, 'UNKNOWN');
  assert.equal(owned.row.error_message, ownedWeiboMarker + 'Publication outcome is unconfirmed. Verify the platform before any retry.');
  assert.equal((await createPublishTaskRunner({ db: owned, work: () => assert.fail('must not replay') })(1)).status, 'UNKNOWN');

  const ordinary = database();
  const ordinaryUnknown = await createPublishTaskRunner({ db: ordinary, work: async (_, beforeSend) => {
    await beforeSend(); throw new Error('ordinary receipt was not confirmed');
  } })(1);
  assert.equal(ordinaryUnknown.status, 'UNKNOWN');
  assert.equal(ordinary.row.error_message.startsWith(ownedWeiboMarker), false);
});

test('owned Weibo marker survives PREPARE_FAILED and is consumed only by a confirmed POSTED result', async () => {
  const db = database();
  db.row.error_message = ownedWeiboMarker;
  const failed = await createPublishTaskRunner({ db, work: async () => { throw new Error('poster missing'); } })(1);
  assert.equal(failed.status, 'PREPARE_FAILED');
  assert.equal(db.row.error_message.startsWith(ownedWeiboMarker), true);
  const posted = await createPublishTaskRunner({ db, work: successfulWork })(1);
  assert.equal(posted.status, 'POSTED');
  assert.equal(db.row.error_message, null);
});

test('legacy failures, in-flight attempts, unknown states and restarts never auto-release ownership', async () => {
  for (const status of ['FAILED', 'PREPARING', 'PUBLISHING', 'UNKNOWN', 'UNRECOGNIZED']) {
    const db = database(status);
    const response = await createPublishTaskRunner({ db, work: () => assert.fail('must not submit') })(1);
    assert.equal(response.status, status); assert.equal(response.retryable, false); assert.equal(response.blocked, true);
    assert.equal(db.row.status, status);
  }
});

test('failed claim acknowledgement never resets a possibly owned row', async () => {
  for (const phase of ['before', 'after']) {
    const db = database();
    db[phase] = query => { if (query === sql.claim) throw new Error('DB claim acknowledgement lost'); };
    await assert.rejects(createPublishTaskRunner({ db, work: () => assert.fail('must not submit') })(1));
    assert.deepEqual(db.history.map(entry => entry.query), [sql.claim]);
    assert.equal(db.row.status, phase === 'after' ? 'PREPARING' : 'PENDING');
  }
});

test('failed boundary persistence stops the provider before the external request', async () => {
  const db = database(); let submissions = 0;
  db.before = query => { if (query === sql.start) throw new Error('DB unavailable'); };
  const response = await createPublishTaskRunner({ db, work: async (_id, beforeSend) => {
    await beforeSend(); submissions++; return result;
  } })(1);
  assert.equal(submissions, 0); assert.equal(response.status, 'UNKNOWN');
  assert.equal(response.retryable, false);
});

test('acknowledged provider success with failed accounting preserves UNKNOWN and the known external URL', async () => {
  const db = database();
  db.before = query => { if (query === sql.posted) throw new Error('DB result write failed'); };
  const response = await createPublishTaskRunner({ db, work: successfulWork })(1);
  assert.equal(response.status, 'UNKNOWN'); assert.equal(response.externalUrl, result.externalUrl);
  assert.equal(response.retryable, false);
});

test('lost POSTED acknowledgement never downgrades a durable success', async () => {
  const db = database();
  db.after = query => { if (query === sql.posted) throw new Error('DB acknowledgement lost after commit'); };
  const response = await createPublishTaskRunner({ db, work: successfulWork })(1);
  assert.equal(db.row.status, 'POSTED'); assert.equal(response.status, 'POSTED');
  assert.equal(response.ok, true); assert.equal(response.externalUrl, result.externalUrl);
});

test('failure to persist UNKNOWN leaves the in-flight state blocked', async () => {
  const db = database(), errors = [];
  db.before = query => { if ([sql.posted, sql.unknown].includes(query)) throw new Error('DB write failed'); };
  const response = await createPublishTaskRunner({ db, work: successfulWork, onPersistenceError: error => errors.push(error) })(1);
  assert.equal(db.row.status, 'PUBLISHING'); assert.equal(response.blocked, true);
  assert.equal(response.retryable, false); assert.equal(errors.length, 1);
});

test('total database outage after submission reports uncertainty rather than success or retryability', async () => {
  const db = database();
  const response = await createPublishTaskRunner({ db, work: async (_id, beforeSend) => {
    await beforeSend(); db.before = () => { throw new Error('DB outage'); }; return result;
  } })(1);
  assert.equal(response.status, 'UNKNOWN'); assert.equal(response.ok, false); assert.equal(response.retryable, false);
  assert.equal(db.row.status, 'PUBLISHING');
});

test('loss of ownership before result persistence does not overwrite a protected state', async () => {
  const db = database();
  const response = await createPublishTaskRunner({ db, work: async (_id, beforeSend) => {
    await beforeSend(); db.row.status = 'UNKNOWN'; return result;
  } })(1);
  assert.equal(response.status, 'UNKNOWN'); assert.equal(response.blocked, true);
});

test('the external boundary may only be entered once', async () => {
  const db = database();
  const response = await createPublishTaskRunner({ db, work: async (_id, beforeSend) => {
    await beforeSend(); await beforeSend(); return result;
  } })(1);
  assert.equal(response.status, 'UNKNOWN');
  assert.equal(db.history.filter(entry => entry.query === sql.start).length, 1);
});

test('providers cannot report POSTED without using the submission boundary', async () => {
  const db = database();
  const response = await createPublishTaskRunner({ db, work: async () => result })(1);
  assert.equal(response.status, 'PREPARE_FAILED'); assert.equal(response.ok, false);
});

test('invalid or missing log IDs never invoke providers', async () => {
  const db = database();
  const publish = createPublishTaskRunner({ db, work: () => assert.fail('must not submit') });
  for (const id of [0, -1, NaN, Infinity, 1.5, Number.MAX_SAFE_INTEGER + 1, '1']) await assert.rejects(publish(id));
  assert.equal(db.history.length, 0);
  db.row = null;
  await assert.rejects(publish(1), /not found/);
});

test('read-only login failure stays safely queued with an authentication marker', async () => {
  const db = database();
  const response = await createPublishTaskRunner({ db, work: async () => {
    throw new WeiboAuthenticationError('Log in again');
  } })(1);
  assert.equal(response.status, 'PREPARE_FAILED');
  assert.equal(response.authenticationRequired, true);
  assert.ok(!db.history.some(entry => entry.query === sql.start));
});

test('definite authentication rejection can be retried without replaying unknown outcomes', async () => {
  const db = database();
  const response = await createPublishTaskRunner({ db, work: async (_, beforeSend) => {
    await beforeSend(); throw new WeiboAuthenticationError('Explicitly not logged in', true);
  } })(1);
  assert.equal(response.status, 'PREPARE_FAILED');
  assert.equal(response.authenticationRequired, true);
  assert.equal((await createPublishTaskRunner({ db, work: successfulWork })(1)).status, 'POSTED');
  const unknown = database('UNKNOWN');
  unknown.row.error_message = 'Publication outcome is unconfirmed. Verify the platform before any retry.';
  assert.equal((await createPublishTaskRunner({ db: unknown, work: () => assert.fail('must not send') })(1)).status, 'UNKNOWN');
});

test('authentication recovery cannot release another platform or a known external result', async () => {
  for (const variant of ['other-platform', 'known-url']) {
    const db = database();
    if (variant === 'other-platform') db.row.platform = 'QQ_CHANNEL';
    else db.row.external_url = 'https://example.invalid/existing';
    const response = await createPublishTaskRunner({ db, work: async (_, beforeSend) => {
      await beforeSend(); throw new WeiboAuthenticationError('fixture rejection', true);
    } })(1);
    assert.equal(response.status, 'PUBLISHING'); assert.equal(response.retryable, false);
  }
});

test('identity verification failure stays PREPARE_FAILED without requesting another login', async () => {
  const db = database();
  const failed = await createPublishTaskRunner({ db, work: async () => {
    throw new WeiboSecurityError('账号暂时无法发博，请完成身份验证');
  } })(1);
  assert.equal(failed.status, 'PREPARE_FAILED'); assert.equal(failed.authenticationRequired, false);
  assert.match(db.row.error_message, /身份验证/);
  assert.ok(!db.history.some(entry => entry.query === sql.start));
});

import { preparePoster } from './poster.mjs';
import { publishWeiboWeb } from './weibo-web.mjs';
import { rm } from 'node:fs/promises';

test('rejects declared and streamed oversize posters before decoding', async () => {
  for (const response of [new Response('x', { headers: { 'content-length': '16000000' } }),
    new Response(Buffer.alloc(16_000_000)), new Response('')]) {
    await assert.rejects(preparePoster('a', async () => response), /invalid size/);
  }
});

test('poster dimensions, upload acknowledgement and send boundary', async t => {
  const { default: sharp } = await import('sharp');
  const png = await sharp({ create: { width: 1800, height: 2700, channels: 3, background: 'red' } }).png().toBuffer();
  const posterPath = await preparePoster('a', async () => new Response(png));
  t.after(() => rm(posterPath));
  const meta = await sharp(posterPath).metadata();
  assert.deepEqual([meta.format, meta.width, meta.height], ['jpeg', 1067, 1600]);
  const huge = Buffer.from('<svg width="8000" height="6000" xmlns="http://www.w3.org/2000/svg"></svg>');
  await assert.rejects(preparePoster('a', async () => new Response(huge)), /pixel limit/i);
  for (const scenario of ['ok', 'rejected', 'invalid', 'missing', 'lost']) {
    const db = database(), calls = [];
    const fetchImpl = async (url, request) => {
      if (url === 'https://weibo.com/') return new Response('try{window.$CONFIG = {"user":{"id":123,"watermark":{"nick":"tester"}}};}catch(e){}');
      if (request.method === 'GET') return Response.json({ ok: 1, data: [] });
      if (url.startsWith('https://picupload.weibo.com/')) {
        calls.push('upload');
        assert.equal(db.row.status, 'PREPARING');
        assert.equal(request.redirect, 'manual');
        assert.equal(new URL(url).searchParams.get('nick'), 'tester');
        assert.equal(Number(new URL(url).searchParams.get('file_size')), request.body.length);
        if (scenario === 'rejected') return Response.json({ ok: 0, pic: { pid: 'x' } });
        return Response.json({ pic: { pid: scenario === 'invalid' ? '' : 'abc123' } });
      }
      calls.push('post');
      assert.equal(db.row.status, 'PUBLISHING');
      assert.deepEqual(JSON.parse(request.body.get('pic_id')), [{ type: 'image/jpeg', pid: 'abc123' }]);
      if (scenario === 'lost') throw new Error('timeout');
      return Response.json(scenario === 'missing' ? { ok: 1 } : { ok: 1, data: { uid: '123', mid: '456' } });
    };
    const run = createPublishTaskRunner({ db, work: (_, beforeSend) => publishWeiboWeb('body', {
      posterPath, beforeSend, fetchImpl, config: { cookie: 'fixture', fingerprint: 'fixture', endpoint: 'https://www.weibo.com/ajax/statuses/update' },
    }) });
    const failed = ['rejected', 'invalid'].includes(scenario);
    assert.equal((await run(1)).status, failed ? 'PREPARE_FAILED' : scenario === 'ok' ? 'POSTED' : 'UNKNOWN');
    if (!failed) await run(1);
    assert.deepEqual(calls, failed ? ['upload'] : ['upload', 'post']);
  }
});

import { publishTieba, tiebaHealth, tiebaForumsHealth, TiebaUncertain, threadReceipt, tiebaSubject } from './tieba.mjs';

test('Tieba checks the exact modern or legacy thread response and a consistent thread id', async () => {
  const endpoint = 'https://tieba.baidu.com/c/c/thread/add_pc';
  const receipt = (body, url = endpoint, method = 'POST', ok = true) => threadReceipt({
    url: () => url, request: () => ({ method: () => method }), ok: () => ok, json: async () => body,
  });
  const valid = { error_code: '0', thread_id: '2345' };
  assert.equal(await receipt(valid, endpoint + '?client=pc'), '2345');
  assert.equal(await receipt({ error_code: 0, data: { tid: 42 } }), '42');
  assert.equal(await receipt({ no: 0, data: { tid: '7' } }, 'https://tieba.baidu.com/f/commit/thread/add'), '7');
  for (const invalid of [{ thread_id: '1' }, { error_code: 0 }, { ...valid, no: 1 },
    { ...valid, data: { tid: 9 } }, { ...valid, thread_id: 1e18 }, { ...valid, thread_id: [123] },
    { ...valid, anti: { need_vcode: 1 } }, { ...valid, error_code: 4 }, { ...valid, success: false }]) {
    assert.equal(await receipt(invalid), null);
  }
  assert.equal(await receipt(valid, endpoint, 'GET'), null);
  assert.equal(await receipt(valid, endpoint, 'POST', false), null);
  assert.equal(await receipt(valid, endpoint.replace('tieba.baidu.com', 'example.org')), null);
  assert.equal(await receipt(valid, endpoint + '/preview'), null);
});

test('Tieba qualifies short film titles without changing a valid heading or the original film', () => {
  const film = { title: '四字片名', release_year: '2025' };
  assert.equal(tiebaSubject(film), '四字片名（2025）');
  assert.equal(film.title, '四字片名');
  assert.equal(tiebaSubject({ title: '海', media_type: 'tv' }), '《海》剧集推荐');
  assert.equal(tiebaSubject({ title: '海', release_year: '202x' }), '《海》电影推荐');
  for (const length of [5, 31]) assert.equal(tiebaSubject({ title: '影'.repeat(length) }), '影'.repeat(length));
  for (const title of ['', '  ', '片\n名', '影'.repeat(32)]) assert.throws(() => tiebaSubject({ title }));
});

test('Tieba editor timeouts before the send boundary are safe preparation failures', async () => {
  const db = database(); db.row.platform = 'TIEBA';
  const run = createPublishTaskRunner({ db, work: (_, beforeSend) => publishTieba({
    title: 'subject', target_ref: 'test', account_key: 'default', enabled: 1, target_platform: 'TIEBA',
  }, 'body', { env: { TIEBA_ENABLED: 'true', TIEBA_FORUM: 'test' }, confirmedForum: 'test', beforeSend,
    prepareMedia: async () => null, checkInterval: async () => ({ status: 'CLEAR' }), open: async (_, fn) => fn({
      loggedIn: true, allowed: true, prepare: async () => { throw Object.assign(new Error('timeout'), { name: 'TimeoutError' }); },
    }) }) });
  assert.equal((await run(1)).status, 'PREPARE_FAILED');
  assert.match(db.row.error_message, /尚未提交/);
});
import { checkDaily, checkManualShare, checkStoredShare, checkTiebaShare, dailyMarker, publicationLink, renderPublication } from './publish-task.mjs';

test('admin links require eligible manual Weibo or Tieba publication, including retries', () => {
  const weibo = { platform: 'WEIBO', enabled: 1, resource_source: 'ADMIN_MANUAL',
    owned_eligible: 1, error_message: ownedWeiboMarker + 'Failed before publication' };
  const tieba = { ...weibo, platform: 'TIEBA', error_message: null };
  checkManualShare(weibo, true);
  checkManualShare(tieba, false);
  checkManualShare({ ...weibo, resource_source: 'GYING_PUBLISHED' }, true);
  checkManualShare({ ...weibo, resource_source: 'RESOURCE_HUB', error_message: null }, false);
  assert.throws(() => checkManualShare(weibo, false));
  assert.throws(() => checkManualShare({ ...weibo, error_message: null }, true));
  assert.throws(() => checkManualShare({ ...weibo, resource_source: 'RESOURCE_HUB' }, true));
  assert.throws(() => checkManualShare({ ...tieba, platform: 'QQ_CHANNEL' }, false));
  for (const change of [{ owned_eligible: 0 }, { enabled: 0 }, { resource_source: 'USER' }]) {
    assert.throws(() => checkManualShare({ ...weibo, ...change }, true));
    assert.throws(() => checkManualShare({ ...tieba, ...change }, false));
  }
});

test('manual links retain query and fragment and use a separate short code only when needed', () => {
  const url = 'https://pan.quark.cn/s/test_only';
  const link = { platform: 'TIEBA', resource_source: 'ADMIN_MANUAL', resource_url: url, resource_code: ' Ab42 ' };
  assert.equal(publicationLink(link), url + '\n提取码：Ab42');
  const embedded = 'https://pan.xunlei.com/s/test_only?pwd=Test#folder';
  assert.equal(publicationLink({ ...link, platform: 'WEIBO', resource_url: embedded }), embedded);
  for (const resource_code of [null, '短码', 'aaa', 'abcd\ntext', '123456789']) {
    assert.equal(publicationLink({ ...link, resource_code }), url);
  }
  assert.equal(publicationLink({ ...link, resource_source: 'GYING_PUBLISHED' }), url + '\n提取码：Ab42');
  assert.equal(publicationLink({ ...link, platform: 'WEIBO', resource_source: 'GYING_PUBLISHED' }), url);
});

test('Tieba templates keep punctuation, line breaks, embedded codes and literal placeholder-like values', () => {
  const row = { platform: 'TIEBA', resource_source: 'ADMIN_MANUAL', resource_url: 'https://pan.quark.cn/s/Test_1',
    resource_code: 'Ab42', title: '标题 $& {{link}}', release_year: '2026', media_type: 'tv', summary: '简介 $1 {{title}}' };
  const linked = row.resource_url + '\n提取码：Ab42';
  for (const template of ['{{link}}', '链接:{{link}}', '分享链接：{{link}}。', '《{{link}}》，请查收！',
    '【{{link}}】', '下载（{{link}}）', '链接\r\n{{link}}\r\n\r\n结束', '“{{link}}”\n{{link}}']) {
    assert.equal(renderPublication({ ...row, template }), template.replaceAll('{{link}}', linked));
  }
  assert.equal(renderPublication({ ...row, template: '{{title}}（{{year}}）{{type}}\n{{link}}\n{{intro}}' }),
    row.title + '（2026）剧集\n' + linked + '\n' + row.summary);
  const embedded = row.resource_url + '?pwd=Cd34&key=$&value={{intro}}#folder';
  assert.equal(renderPublication({ ...row, resource_url: embedded, template: '地址：{{link}}；可用' }), '地址：' + embedded + '；可用');
});

test('Tieba rejects a merged share ID, changed query or extended extraction code before opening the editor', () => {
  const row = { platform: 'TIEBA', resource_url: 'https://pan.quark.cn/s/Test', summary: 'other' };
  for (const template of ['无链接', 'https://example.invalid/?url={{link}}', '{{link}}x', '{{link}}_other',
    '{{link}}?pwd=old1', '{{link}}#other', '{{link}}{{intro}}', '{{link}}{{link}}', '{{link}}\n{{link}}x']) {
    assert.throws(() => renderPublication({ ...row, template }), /完整分享链接.*尚未提交/);
  }
  assert.throws(() => renderPublication({ ...row, resource_code: 'Ab42', template: '{{link}}5' }), /尚未提交/);
  assert.throws(() => renderPublication({ ...row, resource_url: row.resource_url + '?pwd=Cd34',
    template: '{{link}}&pwd=old1' }), /尚未提交/);
});

test('QQ and Weibo retain their link format and summary lengths', () => {
  const row = { resource_url: 'https://pan.quark.cn/s/Test', summary: '影'.repeat(601), template: '{{link}}\n{{intro}}' };
  assert.equal(renderPublication({ ...row, platform: 'QQ_CHANNEL' }),
    '[查看资源](' + row.resource_url + ')\n' + '影'.repeat(599) + '…');
  assert.equal(renderPublication({ ...row, platform: 'WEIBO' }), row.resource_url + '\n' + row.summary);
});

const share = { id: 9, movie_id: 'film', provider: 'QUARK', resource_source: 'ADMIN_MANUAL',
  resource_url: 'https://pan.quark.cn/s/test_only', resource_code: 'Ab42' };

test('share checks only probe a stored, eligible resource and return the original binding without a URL or code', async () => {
  let current = share;
  const db = { async query(query, params) {
    assert.equal(query, sql.resource);
    assert.deepEqual(params, [9]);
    return [current ? [{ ...current }] : []];
  } };
  const success = await checkStoredShare(db, 9, async row => {
    assert.deepEqual(row, share);
    return 'AVAILABLE';
  });
  assert.deepEqual(success, { resourceId: 9, movieId: 'film', provider: 'QUARK', status: 'AVAILABLE',
    urlHash: createHash('sha256').update(share.resource_url).digest('hex') });
  assert.equal((await checkStoredShare(db, 9, async () => 'UNAVAILABLE')).status, 'UNAVAILABLE');
  assert.equal((await checkStoredShare(db, 9, async () => { throw new Error('provider detail'); })).status, 'INDETERMINATE');
  assert.equal(await checkStoredShare(db, 9, async () => {
    current = { ...share, resource_code: 'abcd' };
    return 'AVAILABLE';
  }), null);
  let probes = 0;
  current = { ...share, id: 10 };
  assert.equal(await checkStoredShare(db, 9, () => { probes++; }), null);
  current = null;
  for (const id of [9, 'https://example.invalid', 0, -1, 1.2, Number.MAX_SAFE_INTEGER + 1]) {
    assert.equal(await checkStoredShare(db, id, () => { probes++; }), null);
  }
  assert.equal(probes, 0);
});

const selected = { ...share, id: 1, platform: 'TIEBA', target_platform: 'TIEBA', status: 'PREPARING',
  target_id: 7, target_ref: 'test', account_key: 'default', enabled: 1, auto_post_enabled: 1,
  resource_link_id: share.id, owned_eligible: 1, title: 'subject', error_message: null, template: null };

test('Tieba rejects changed bindings after the editor and after the remote check', async () => {
  for (const changed of [{ status: 'UNKNOWN' }, { enabled: 0 }, { owned_eligible: 0 }, { target_id: 8 },
    { target_ref: 'other' }, { movie_id: 'Film' }, { resource_link_id: 10 }, { provider: 'BAIDU' },
    { resource_code: null }, { resource_url: share.resource_url + 'x' }, { resource_source: 'USER' },
    { platform: 'WEIBO' }, { target_platform: 'WEIBO' }, { account_key: 'other' }, { auto_post_enabled: 0 }]) {
    const updated = { ...selected, ...changed };
    assert.equal(await checkTiebaShare(selected, async () => updated, () => assert.fail('stale probe')), 'CHANGED');
    let current = selected;
    const result = await checkTiebaShare(selected, async () => current, async () => {
      current = updated;
      return 'AVAILABLE';
    });
    assert.equal(result, 'CHANGED');
  }
});

test('a failed live check leaves the Tieba draft in PREPARE_FAILED and a retry must verify it again', async () => {
  const db = database();
  db.row.platform = 'TIEBA';
  const calls = [];
  let verify;
  const run = createPublishTaskRunner({ db, work: (_, beforeSend) => publishTieba(selected, selected.resource_url, {
    env: { TIEBA_ENABLED: 'true', TIEBA_FORUM: 'test' }, confirmedForum: 'test',
    checkInterval: async () => ({ status: 'CLEAR' }), prepareMedia: async () => null,
    checkShare: () => checkTiebaShare(selected, async () => {
      calls.push('read');
      return selected;
    }, verify),
    beforeSend: async row => { calls.push('boundary'); await beforeSend(row); },
    open: async (_, action) => action({ loggedIn: true, allowed: true,
      prepare: async () => calls.push('draft'), verifyDraft: async () => calls.push('recheck'), submit: async () => { calls.push('submit'); return '321'; } }),
  }) });
  for (const [status, reason] of [['UNAVAILABLE', /失效/], ['INDETERMINATE', /暂时无法/], ['timeout', /暂时无法/]]) {
    calls.length = 0;
    verify = async () => {
      calls.push('probe');
      if (status === 'timeout') throw new Error('provider timeout private-data');
      return status;
    };
    assert.equal((await run(1)).status, 'PREPARE_FAILED');
    assert.match(db.row.error_message, reason);
    assert.doesNotMatch(db.row.error_message, /private-data/);
    assert.deepEqual(calls, ['draft', 'read', 'probe', 'read']);
  }
  assert.ok(!db.history.some(entry => entry.query === sql.startTieba));
  calls.length = 0;
  verify = async () => { calls.push('probe'); return 'AVAILABLE'; };
  assert.equal((await run(1)).status, 'POSTED');
  assert.equal((await run(1)).reused, true);
  assert.deepEqual(calls, ['draft', 'read', 'probe', 'read', 'recheck', 'boundary', 'submit']);
});

test('a draft changed during the live share check fails before the send boundary', async () => {
  const db = database();
  db.row.platform = 'TIEBA';
  let draft;
  let submissions = 0;
  const run = createPublishTaskRunner({ db, work: (_, beforeSend) => publishTieba(selected, selected.resource_url, {
    env: { TIEBA_ENABLED: 'true', TIEBA_FORUM: 'test' }, confirmedForum: 'test', beforeSend,
    checkInterval: async () => ({ status: 'CLEAR' }), prepareMedia: async () => null,
    checkShare: async () => { draft = '旧草稿'; return 'AVAILABLE'; },
    open: async (_, action) => action({ loggedIn: true, allowed: true,
      prepare: async (_, body) => { draft = body; },
      verifyDraft: async (_, body) => { if (body !== draft) throw new Error('changed'); },
      submit: async () => { submissions++; return '321'; } }),
  }) });
  assert.equal((await run(1)).status, 'PREPARE_FAILED');
  assert.match(db.row.error_message, /提交前草稿核对失败.*尚未提交/);
  assert.equal(submissions, 0);
  assert.ok(!db.history.some(entry => entry.query === sql.startTieba));
});

test('a changed Tieba selection stops before submit, a lost start acknowledgement blocks replay', async () => {
  for (const changed of [true, false]) {
    const db = database();
    db.row.platform = 'TIEBA';
    let submissions = 0;
    let statement;
    db.execute = async (sql, params) => {
      statement = { sql, params };
      if (changed) return [{ affectedRows: 0 }];
      await db.query(sql, params);
      throw new Error('DB acknowledgement lost');
    };
    const run = createPublishTaskRunner({ db, work: (_, beforeSend) => publishTieba(selected, selected.resource_url, {
      env: { TIEBA_ENABLED: 'true', TIEBA_FORUM: 'test' }, confirmedForum: 'test', beforeSend,
      checkInterval: async () => ({ status: 'CLEAR' }), prepareMedia: async () => null, checkShare: async () => 'AVAILABLE',
      open: async (_, action) => action({ loggedIn: true, allowed: true,
        prepare: async () => {}, verifyDraft: async () => {},
        submit: async () => { submissions++; return '321'; } }),
    }) });
    const response = await run(1);
    assert.equal(statement.sql, sql.startTieba);
    assert.deepEqual(statement.params, [1, 7, 9, 'film', null, 'test', 1, null,
      'QUARK', 'ADMIN_MANUAL', share.resource_url, 'Ab42']);
    assert.equal(response.status, changed ? 'PREPARE_FAILED' : 'UNKNOWN');
    assert.equal(response.retryable, changed);
    if (!changed) assert.equal((await run(1)).blocked, true);
    assert.equal(submissions, 0);
  }
});

test('daily posts require a matching queue marker, target, schedule and verified share', () => {
  for (const platform of ['WEIBO', 'TIEBA']) {
    const row = { platform, target_platform: platform, enabled: 1, auto_post_enabled: 1,
      owned_eligible: 1, error_message: dailyMarker };
    checkDaily({ ...row, resource_source: 'GYING_PUBLISHED' }, true, false);
    checkDaily({ ...row, resource_source: 'RESOURCE_HUB' }, true, false);
    for (const change of [{ enabled: 0 }, { auto_post_enabled: 0 }, { owned_eligible: 0 },
      { resource_source: 'ADMIN_MANUAL' }, { error_message: '[MANUAL_WEIBO_OWNED] ' }, { target_platform: 'QQ_CHANNEL' }]) {
      assert.throws(() => checkDaily({ ...row, ...change }, true, false));
    }
    assert.throws(() => checkDaily(row, false, false));
    assert.throws(() => checkDaily(row, true, true));
  }
});

test('Tieba defaults off, read-only probe and manual single-forum controls', async () => {
  const row = { title: '测试', account_key: 'default', enabled: 1, target_ref: '测试', target_platform: 'TIEBA' };
  const env = { TIEBA_ENABLED: 'true', TIEBA_FORUM: '测试' };
  const calls = [];
  const open = async (config, action) => {
    calls.push('probe');
    return action({ loggedIn: true, allowed: true,
      prepare: async (_, body, file) => calls.push([body, file]), verifyDraft: async () => {}, submit: async () => { calls.push('send'); return '321'; } });
  };
  const opts = { env, confirmedForum: '测试', checkInterval: async () => ({ status: 'CLEAR' }), prepareMedia: async () => 'poster.jpg',
    checkShare: async () => 'AVAILABLE', beforeSend: async () => calls.push('boundary'), open };
  assert.equal((await tiebaHealth({ env: {}, open })).status, 'DISABLED');
  for (const overrides of [{ env: {} }, { confirmedForum: '' }, { confirmedForum: '其他' },
    { checkInterval: async () => { throw new Error('cooldown'); } }]) {
    await assert.rejects(publishTieba(row, 'body', { ...opts, ...overrides }));
  }
  await assert.rejects(publishTieba({ ...row, title: '影'.repeat(32) }, 'body', opts));
  await assert.rejects(publishTieba(row, '影'.repeat(2001), opts));
  assert.deepEqual(calls, []);
  assert.equal((await publishTieba({ ...row, auto_post_enabled: 1 }, 'body', opts)).externalUrl, 'https://tieba.baidu.com/p/321');
  assert.deepEqual(calls, ['probe', ['body', 'poster.jpg'], 'boundary', 'send']);
  calls.length = 0;
  for (const loggedIn of [true, false]) {
    const denied = async (_, fn) => fn({ loggedIn, allowed: false });
    assert.equal((await tiebaHealth({ env, open: denied })).status, loggedIn ? 'DENIED' : 'EXPIRED');
    await assert.rejects(publishTieba(row, 'body', { ...opts, open: denied }));
  }
  assert.equal((await tiebaHealth(opts)).ready, true);
  assert.deepEqual(calls, ['probe']);
  assert.equal((await publishTieba(row, 'body', opts)).externalUrl, 'https://tieba.baidu.com/p/321');
  assert.deepEqual(calls, ['probe', 'probe', ['body', 'poster.jpg'], 'boundary', 'send']);
});

test('additional Tieba forums require individual permission and exact confirmation', async () => {
  const env = { TIEBA_ENABLED: 'true', TIEBA_FORUM: '电影', TIEBA_ADDITIONAL_FORUMS: '网盘资源,电影, /无效' };
  const visited = [];
  const open = async ({ forum }, action) => {
    visited.push(forum);
    return action({ loggedIn: true, allowed: forum === '网盘资源', prepare: async () => {}, verifyDraft: async () => {}, submit: async () => '456' });
  };
  const health = await tiebaForumsHealth({ env, open });
  assert.deepEqual(health.forums.map(item => [item.forum, item.status]), [['电影', 'DENIED'], ['网盘资源', 'READY']]);
  assert.equal(health.ready, false);
  const row = { title: '测试影片标题', account_key: 'default', enabled: 1, target_ref: '网盘资源', target_platform: 'TIEBA' };
  const opts = { env, open, confirmedForum: '网盘资源', prepareMedia: async () => null, beforeSend: async () => {},
    checkShare: async () => 'AVAILABLE', checkInterval: async () => ({ status: 'CLEAR' }) };
  await assert.rejects(publishTieba(row, 'body', { ...opts, confirmedForum: '电影' }));
  await assert.rejects(publishTieba({ ...row, target_ref: '其他' }, 'body', { ...opts, confirmedForum: '其他' }));
  assert.deepEqual(visited, ['电影', '网盘资源']);
  assert.equal((await publishTieba(row, 'body', opts)).externalUrl, 'https://tieba.baidu.com/p/456');
  assert.equal(visited.at(-1), '网盘资源');
});

test('Tieba rechecks the live gate after claim and never opens a blocked editor', async () => {
  for (const [status, reason] of [['UNKNOWN', /#42 发布结果未确认/], ['PREPARING', /#42 正在处理/],
    ['PUBLISHING', /#42 正在处理/], ['COOLDOWN', /2 分钟/], ['ERROR', /无法核对/]]) {
    const db = database(); db.row.platform = 'TIEBA';
    let opened = false;
    const run = createPublishTaskRunner({ db, work: (_, beforeSend) => publishTieba({
      title: 'subject', target_ref: 'test', account_key: 'default', enabled: 1, target_platform: 'TIEBA',
    }, 'body', { env: { TIEBA_ENABLED: 'true', TIEBA_FORUM: 'test' }, confirmedForum: 'test', beforeSend,
      checkInterval: async () => ({ status, logId: 42, retryAfterSeconds: 61 }),
      open: async () => { opened = true; } }) });
    assert.equal((await run(1)).status, 'PREPARE_FAILED');
    assert.match(db.row.error_message, reason);
    assert.equal(opened, false);
  }
});

test('Tieba browser network errors before the click cannot strand an UNKNOWN, after it they must', async () => {
  for (const sending of [false, true]) {
    const db = database(); db.row.platform = 'TIEBA';
    const fail = async () => { throw new Error('net::ERR_CONNECTION_RESET private-data'); };
    const run = createPublishTaskRunner({ db, work: (_, beforeSend) => publishTieba({
      title: 'subject', target_ref: 'test', account_key: 'default', enabled: 1, target_platform: 'TIEBA',
    }, 'body', { env: { TIEBA_ENABLED: 'true', TIEBA_FORUM: 'test' }, confirmedForum: 'test', beforeSend,
      checkInterval: async () => ({ status: 'CLEAR' }), checkShare: async () => 'AVAILABLE', prepareMedia: async () => null,
      open: async (_, fn) => fn({ loggedIn: true, allowed: true, prepare: sending ? async () => {} : fail,
        verifyDraft: async () => {}, submit: fail }) }) });
    assert.equal((await run(1)).status, sending ? 'UNKNOWN' : 'PREPARE_FAILED');
    assert.doesNotMatch(db.row.error_message, /private-data/);
    if (!sending) assert.match(db.row.error_message, /编辑器填写.*尚未提交/);
  }
});

test('Tieba challenge, timeout and lost receipts block further attempts', async () => {
  for (const mode of ['challenge', 'timeout', 'lost', 'invalid']) {
    const db = database(); db.row.platform = 'TIEBA';
    let attempts = 0;
    const run = createPublishTaskRunner({ db, work: (_, beforeSend, confirmedForum) => publishTieba({
      title: 'subject', target_ref: 'test', account_key: 'default', enabled: 1, target_platform: 'TIEBA',
    }, 'body', { env: { TIEBA_ENABLED: 'true', TIEBA_FORUM: 'test' }, confirmedForum, beforeSend,
      prepareMedia: async () => null, checkInterval: async () => ({ status: 'CLEAR' }), checkShare: async () => 'AVAILABLE',
      open: async (_, fn) => {
        attempts++;
        if (mode === 'challenge') throw new TiebaUncertain();
        if (mode === 'timeout') throw new Error('timeout');
        return fn({ loggedIn: true, allowed: true, prepare: async () => {}, verifyDraft: async () => {}, submit: async () => {
          if (mode === 'lost') throw new Error('lost');
          return null;
        } });
      } }) });
    assert.equal((await run(1, 'test')).status, 'UNKNOWN');
    assert.equal((await run(1, 'test')).blocked, true);
    assert.equal(attempts, 1);
  }
});
