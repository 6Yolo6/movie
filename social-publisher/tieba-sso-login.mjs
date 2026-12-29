import fs from 'node:fs/promises';
import { setTimeout as delay } from 'node:timers/promises';
import { activity } from './service-activity.mjs';
import { acquireTiebaProfile, tiebaProfile } from './tieba.mjs';

const passport = 'https://passport.baidu.com';
const forum = 'https://tieba.baidu.com';
export const TIEBA_LOGIN_URL = passport + '/v2/?login&u=https%3A%2F%2Ftieba.baidu.com%2F';
const qrSelector = 'img.tang-pass-qrcode-img';
const lifetime = 5 * 60 * 1000;
let current;

function view(attempt) {
  return { status: attempt?.status || 'IDLE', verificationImage: attempt?.verificationImage || null,
    expiresAt: attempt?.expiresAt || null, updatedAt: attempt?.updatedAt || null };
}

async function launchProfile(profile) {
  const { chromium } = await import('playwright-core');
  return chromium.launchPersistentContext(profile, {
    executablePath: '/usr/bin/chromium', headless: true, viewport: { width: 1280, height: 900 },
    locale: 'zh-CN', timeout: 15000,
  });
}

async function readQr(page) {
  await page.waitForFunction(selector => {
    const image = document.querySelector(selector);
    return image instanceof HTMLImageElement && image.complete && image.naturalWidth > 0;
  }, qrSelector, { timeout: 15000 });
  if (new URL(page.url()).origin !== passport) throw new Error('Unexpected login origin');
  const image = await page.locator(qrSelector).first().screenshot({ type: 'png', timeout: 5000 });
  if (new URL(page.url()).origin !== passport) throw new Error('Unexpected login origin');
  return 'data:image/png;base64,' + Buffer.from(image).toString('base64');
}

async function checkTieba(page, response) {
  const url = new URL(page.url());
  if (!response?.ok() || url.origin !== forum || url.pathname !== '/') return 'VERIFICATION_REQUIRED';
  try {
    await page.waitForFunction(() => {
      const loggedIn = window.PageData?.user?.is_login;
      return [0, 1, true, false].includes(loggedIn)
        || !!document.querySelector('.vcode_wrap, #vcode-dialog, iframe[src*="captcha"]');
    }, null, { timeout: 6000 });
  } catch { return 'VERIFICATION_REQUIRED'; }
  if (new URL(page.url()).origin !== forum) return 'VERIFICATION_REQUIRED';
  const state = await page.evaluate(() => ({
    authenticated: [1, true].includes(window.PageData?.user?.is_login),
    blocked: !!document.querySelector('.vcode_wrap, #vcode-dialog, iframe[src*="captcha"]'),
  }));
  return state.authenticated && !state.blocked ? 'AUTHORIZED' : 'VERIFICATION_REQUIRED';
}

async function observe(attempt, page, response, waitMs, lifetimeMs) {
  const origin = new URL(page.url()).origin;
  if (origin === forum) return checkTieba(page, response);
  if (origin !== passport || !response?.ok()) return 'VERIFICATION_REQUIRED';
  attempt.verificationImage = await readQr(page);
  const deadline = Date.now() + lifetimeMs;
  attempt.expiresAt = new Date(deadline).toISOString();
  attempt.status = 'WAITING';
  while (Date.now() < deadline) {
    await delay(waitMs, null, { signal: attempt.stop.signal });
    if (Date.now() >= deadline) break;
    const url = new URL(page.url());
    if (url.origin !== passport && url.origin !== forum) return 'VERIFICATION_REQUIRED';
    if (url.origin === forum) {
      const check = await page.goto(forum + '/', { waitUntil: 'domcontentloaded', timeout: 12000 });
      return checkTieba(page, check);
    }
    // A scan indicator or a session cookie alone never proves Tieba login.
    const state = await page.evaluate(() => ({
      expired: /二维码(?:已过期|已失效|失效)/.test(document.body?.innerText || ''),
      blocked: !!document.querySelector('.vcode_wrap, #vcode-dialog, iframe[src*="captcha"]'),
      complete: !!document.querySelector('.tang-pass-login-success, .tang-pass-qrcode-success'),
    }));
    if (state.expired) return 'EXPIRED';
    if (state.blocked) return 'VERIFICATION_REQUIRED';
    if (state.complete) {
      const check = await page.goto(forum + '/', { waitUntil: 'domcontentloaded', timeout: 12000 });
      return checkTieba(page, check);
    }
  }
  return 'EXPIRED';
}

export function startTiebaLogin({ env = process.env, launch = launchProfile, waitMs = 2000, lifetimeMs = lifetime } = {}) {
  if (current?.work) return view(current);
  const release = acquireTiebaProfile();
  if (!release) return view({ status: 'BUSY' });
  const attempt = { status: 'STARTING', stop: new AbortController() };
  current = attempt;
  const finishActivity = activity.beginWork('tieba-login');
  attempt.work = (async () => {
    let status = 'FAILED';
    try {
      const profile = tiebaProfile(env);
      await fs.mkdir(profile, { recursive: true, mode: 0o700 });
      attempt.stop.signal.throwIfAborted();
      const context = await launch(profile);
      attempt.context = context;
      attempt.stop.signal.throwIfAborted();
      const page = await context.newPage();
      const response = await page.goto(TIEBA_LOGIN_URL, { waitUntil: 'domcontentloaded', timeout: 20000 });
      status = await observe(attempt, page, response, waitMs, lifetimeMs);
    } catch {
      status = 'FAILED';
    } finally {
      attempt.verificationImage = null;
      attempt.expiresAt = null;
      await attempt.context?.close().catch(() => {});
      attempt.updatedAt = new Date().toISOString();
      attempt.status = attempt.stop.signal.aborted ? 'IDLE' : status;
      attempt.context = null;
      release();
      attempt.work = null;
      finishActivity(0, attempt.status === 'AUTHORIZED' ? 'complete' : 'error');
    }
  })();
  return view(attempt);
}

export function tiebaLoginStatus() {
  return view(current);
}

export async function closeTiebaLogin() {
  const attempt = current;
  if (!attempt?.work) return;
  attempt.stop.abort();
  await attempt.context?.close().catch(() => {});
  await attempt.work;
}
