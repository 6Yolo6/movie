import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { chromium } from 'playwright-core';

process.env.SOCIAL_ACTIVITY_ENABLED = 'true';
const directory = await fs.mkdtemp(path.join(os.tmpdir(), 'weibo-activity-fixture-'));
process.env.WEIBO_PROFILE_ROOT = directory;
const { activity } = await import('./service-activity.mjs');
const { restoreWeiboSession, startWeiboLogin, weiboLoginStatus } = await import('./weibo-sso-login.mjs');

async function terminal() {
  const deadline = Date.now() + 10_000;
  while (weiboLoginStatus().status === 'WAITING' && Date.now() < deadline) await delay(20);
  assert.notEqual(weiboLoginStatus().status, 'WAITING');
}

test('detached Weibo polling and browser lifetime remain active after HTTP work returns', async context => {
  const closed = { value: false };
  context.mock.method(globalThis, 'fetch', async input => {
    const url = new URL(input);
    assert.ok(['login.sina.com.cn', 'fixture.invalid'].includes(url.hostname));
    if (url.pathname.endsWith('/image')) return new Response('callback({"retcode":20000000,"data":{"qrid":"fixture-id","image":"https://fixture.invalid/qr"}})');
    if (url.pathname === '/qr') return new Response('fixture-image', { headers: { 'content-type': 'image/png' } });
    if (url.pathname.endsWith('/check')) return new Response('callback({"retcode":20000000,"data":{"alt":"fixture-alt"}})');
    throw new Error('Unexpected fixture URL');
  });
  context.mock.method(chromium, 'launch', async () => ({
    async newContext() {
      return {
        async cookies() { return [{ name: 'SUB', value: 'fixture-sub' }, { name: 'WBPSESS', value: 'fixture-session' }]; },
        async newPage() {
          return {
            async goto() { return { async text() { return 'callback({"retcode":0,"crossDomainUrlList":[]})'; } }; },
            async waitForTimeout() {
              assert.equal(activity.snapshot().work.browser.active, 1);
              assert.equal(activity.snapshot().work['weibo-login'].active, 1);
            },
            async evaluate() { return 'fixture-agent'; },
          };
        },
      };
    },
    async close() { closed.value = true; },
  }));
  try {
    await restoreWeiboSession();
    assert.equal(activity.snapshot().work['session-restore'].finished, 1);
    const attempt = await startWeiboLogin();
    assert.equal(attempt.status, 'WAITING');
    assert.equal(activity.snapshot().work['weibo-login'].active, 1);
    await terminal();
    assert.equal(weiboLoginStatus().status, 'AUTHORIZED');
    assert.equal(closed.value, true);
    const snapshot = activity.snapshot();
    assert.equal(snapshot.active, 0);
    assert.equal(snapshot.work.browser.complete, 1);
    assert.equal(snapshot.work['weibo-login'].complete, 1);
    assert.equal(JSON.stringify(snapshot).includes('fixture-alt'), false);
    assert.equal(JSON.stringify(snapshot).includes('fixture-session'), false);
  } finally {
    await fs.rm(directory, { recursive: true, force: true });
  }
});
