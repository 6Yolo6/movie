import assert from 'node:assert/strict';
import { mkdir, mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import test from 'node:test';
import { closeTiebaLogin, startTiebaLogin, tiebaLoginStatus, TIEBA_LOGIN_URL } from './tieba-sso-login.mjs';
import { acquireTiebaProfile, tiebaHealth, tiebaProfile } from './tieba.mjs';

const forum = 'https://tieba.baidu.com/';

async function until(status) {
  for (let i = 0; i < 200; i++) {
    const value = tiebaLoginStatus();
    if (value.status === status) return value;
    await delay(5);
  }
  assert.fail('Expected ' + status + ', got ' + tiebaLoginStatus().status);
}

function browser({ initialUrl, tiebaOk = true, loggedIn = false, homeStatus, initialOk = true } = {}) {
  let url;
  const fixture = { navigations: [], closes: 0, screenshots: 0, scan: {}, launches: 0 };
  const page = {
    async goto(next) {
      fixture.navigations.push(next);
      assert.ok([TIEBA_LOGIN_URL, forum].includes(next));
      url = next === TIEBA_LOGIN_URL && initialUrl ? initialUrl : next;
      return { ok: () => next === forum ? tiebaOk : initialOk };
    },
    url: () => url,
    async waitForFunction(_predicate, selector) {
      if (url === TIEBA_LOGIN_URL) assert.equal(selector, 'img.tang-pass-qrcode-img');
      else return { jsonValue: async () => homeStatus || (loggedIn ? 'AUTHORIZED' : 'NOT_LOGGED_IN') };
    },
    async evaluate() { return fixture.scan; },
    locator(selector) {
      if (selector.includes('captcha')) return { count: async () => 0 };
      assert.equal(selector, 'img.tang-pass-qrcode-img');
      return { first() { return this; }, async screenshot() { fixture.screenshots++; return Buffer.from('qr'); } };
    },
  };
  fixture.redirect = next => { url = next; };
  fixture.launch = async () => {
    fixture.launches++;
    return { async newPage() { return page; }, async close() { fixture.closes++; } };
  };
  return fixture;
}

async function withProfile(run) {
  const root = await mkdtemp(path.join(tmpdir(), 'tieba-fixture-'));
  try { await run({ TIEBA_ACCOUNTS_ROOT: root, TIEBA_ENABLED: 'false' }); }
  finally { await closeTiebaLogin(); await rm(root, { recursive: true, force: true }); }
}

test('official QR is shared by concurrent starts; scanning alone does not authorize or enable posting', async () => {
  await withProfile(async env => {
    const fixture = browser({ loggedIn: true });
    const options = { env, launch: fixture.launch, waitMs: 5 };
    assert.equal(startTiebaLogin(options).status, 'STARTING');
    assert.equal(startTiebaLogin(options).status, 'STARTING');
    const pending = await until('WAITING');
    assert.match(pending.verificationImage, /^data:image\/png;base64,/);
    assert.deepEqual(Object.keys(pending).sort(), ['expiresAt', 'status', 'updatedAt', 'verificationImage']);
    assert.equal(fixture.launches, 1);
    assert.equal(acquireTiebaProfile(), null);
    assert.equal((await tiebaHealth({ env, open: () => assert.fail('no forum probe while disabled') })).status, 'DISABLED');
    fixture.scan = { scanned: true };
    await delay(20);
    assert.equal(tiebaLoginStatus().status, 'WAITING');
    fixture.redirect(forum);
    const result = await until('AUTHORIZED');
    assert.equal(result.verificationImage, null);
    assert.equal(result.expiresAt, null);
    assert.deepEqual(fixture.navigations, [TIEBA_LOGIN_URL, forum]);
    assert.equal(fixture.closes, 1);
    assert.equal((await tiebaHealth({ env })).ready, false);
  });
});

test('unexpected origins, Tieba challenge and missing authenticated state fail closed', async () => {
  await withProfile(async env => {
    for (const cfg of [{ initialUrl: 'https://passport.baidu.com.invalid/' }, { initialUrl: forum, initialOk: false },
      { loggedIn: true, tiebaOk: false }, { loggedIn: false }]) {
      const fixture = browser(cfg);
      startTiebaLogin({ env, launch: fixture.launch, waitMs: 5 });
      if (!cfg.initialUrl) {
        await until('WAITING'); fixture.scan = { complete: true };
      }
      const result = await until(cfg.loggedIn === false ? 'NOT_LOGGED_IN' : 'VERIFICATION_REQUIRED');
      assert.equal(result.verificationImage, null);
      assert.equal(fixture.screenshots, cfg.initialUrl ? 0 : 1);
      assert.equal(fixture.closes, 1);
    }
  });
});

test('an expired QR and shutdown clear the QR and release the shared profile', async () => {
  await withProfile(async env => {
    const fixture = browser();
    startTiebaLogin({ env, launch: fixture.launch, waitMs: 5, lifetimeMs: 50 });
    await until('WAITING');
    assert.equal((await until('EXPIRED')).verificationImage, null);
    const release = acquireTiebaProfile();
    assert.equal(typeof release, 'function');
    assert.equal(startTiebaLogin({ env, launch: fixture.launch }).status, 'BUSY');
    release();
    startTiebaLogin({ env, launch: fixture.launch, waitMs: 5 });
    await until('WAITING');
    await closeTiebaLogin();
    assert.equal(tiebaLoginStatus().status, 'IDLE');
    assert.equal(tiebaLoginStatus().verificationImage, null);
  });
});


test('an existing browser profile is rechecked without a new QR, including after restart', async () => {
  await withProfile(async env => {
    await mkdir(path.join(tiebaProfile(env), 'Default'), { recursive: true });
    for (const homeStatus of ['AUTHORIZED', 'VERIFICATION_REQUIRED', 'UNCONFIRMED', 'NOT_LOGGED_IN']) {
      const fixture = browser({ homeStatus });
      startTiebaLogin({ env, launch: fixture.launch, waitMs: 5 });
      if (homeStatus === 'NOT_LOGGED_IN') {
        await until('WAITING');
        assert.deepEqual(fixture.navigations, [forum, TIEBA_LOGIN_URL]);
        await closeTiebaLogin();
      } else {
        const result = await until(homeStatus);
        assert.equal(result.verificationImage, null);
        assert.equal(fixture.screenshots, 0);
        assert.deepEqual(fixture.navigations, [forum]);
        assert.equal(fixture.closes, 1);
      }
    }
  });
});
