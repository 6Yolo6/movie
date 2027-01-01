import assert from 'node:assert/strict';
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
    } else if (query === sql.start && row?.status === 'PREPARING') {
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
import { checkDaily, dailyMarker } from './publish-task.mjs';

test('daily posts require a matching queue marker, target, schedule and verified share', () => {
  for (const platform of ['WEIBO', 'TIEBA']) {
    const row = { platform, target_platform: platform, enabled: 1, auto_post_enabled: 1,
      owned_eligible: 1, error_message: dailyMarker };
    checkDaily(row, true, false);
    for (const change of [{ enabled: 0 }, { auto_post_enabled: 0 }, { owned_eligible: 0 },
      { error_message: '[MANUAL_WEIBO_OWNED] ' }, { target_platform: 'QQ_CHANNEL' }]) {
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
      prepare: async (_, body, file) => calls.push([body, file]), submit: async () => { calls.push('send'); return '321'; } });
  };
  const opts = { env, confirmedForum: '测试', checkInterval: async () => ({ status: 'CLEAR' }), prepareMedia: async () => 'poster.jpg',
    beforeSend: async () => calls.push('boundary'), open };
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
    return action({ loggedIn: true, allowed: forum === '网盘资源', prepare: async () => {}, submit: async () => '456' });
  };
  const health = await tiebaForumsHealth({ env, open });
  assert.deepEqual(health.forums.map(item => [item.forum, item.status]), [['电影', 'DENIED'], ['网盘资源', 'READY']]);
  assert.equal(health.ready, false);
  const row = { title: '测试影片标题', account_key: 'default', enabled: 1, target_ref: '网盘资源', target_platform: 'TIEBA' };
  const opts = { env, open, confirmedForum: '网盘资源', prepareMedia: async () => null, beforeSend: async () => {},
    checkInterval: async () => ({ status: 'CLEAR' }) };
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
      checkInterval: async () => ({ status: 'CLEAR' }), prepareMedia: async () => null,
      open: async (_, fn) => fn({ loggedIn: true, allowed: true, prepare: sending ? async () => {} : fail,
        submit: fail }) }) });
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
      prepareMedia: async () => null, checkInterval: async () => ({ status: 'CLEAR' }), open: async (_, fn) => {
        attempts++;
        if (mode === 'challenge') throw new TiebaUncertain();
        if (mode === 'timeout') throw new Error('timeout');
        return fn({ loggedIn: true, allowed: true, prepare: async () => {}, submit: async () => {
          if (mode === 'lost') throw new Error('lost');
          return null;
        } });
      } }) });
    assert.equal((await run(1, 'test')).status, 'UNKNOWN');
    assert.equal((await run(1, 'test')).blocked, true);
    assert.equal(attempts, 1);
  }
});
