import fs from 'node:fs/promises';
import path from 'node:path';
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

const avatar = '.top-bar-wrapper .user-or-login .user-avatar';

// Executed in the official page. Only a state code leaves the browser, never an account ID or URL.
function homeState({ forum, avatar, afterHover }) {
  if (location.origin !== forum || location.pathname !== '/') return 'UNCONFIRMED';
  if (document.querySelector('.vcode_wrap, #vcode-dialog, iframe[src*="captcha"]')) return 'VERIFICATION_REQUIRED';
  const visible = node => node.checkVisibility() && node.getBoundingClientRect().height > 0
    && node.getBoundingClientRect().width > 0;
  const all = (selector, root = document) => [...root.querySelectorAll(selector)].filter(visible);
  const legacy = window.PageData?.user?.is_login;
  if ([0, false].includes(legacy) || all('.top-bar-wrapper .user-or-login').some(el => el.innerText.trim() === '登录')) {
    return 'NOT_LOGGED_IN';
  }
  if ([1, true].includes(legacy)) return 'AUTHORIZED';
  if (legacy != null || all(avatar).length !== 1) return false;
  if (!afterHover) return 'CHECK_MENU';
  const personal = all('.pc-main-page-layout .left-nav-wrapper a.menu-item[href*="/home/main"]').some(link => {
    const url = new URL(link.href);
    return url.origin === forum && url.pathname === '/home/main' && !!url.searchParams.get('id')?.trim();
  });
  const accountMenu = all('.popover .menu-list').some(menu => {
    const labels = all('.menu-item', menu).map(item => item.innerText.trim());
    return ['个人主页', '账号设置', '退出登录'].every(label => labels.includes(label));
  });
  return personal && accountMenu ? 'AUTHORIZED' : false;
}

export async function checkTieba(page, response) {
  const home = () => {
    const url = new URL(page.url());
    return url.origin === forum && url.pathname === '/';
  };
  if (!response?.ok() || !home()) return 'VERIFICATION_REQUIRED';
  const readState = async afterHover => {
    const state = await page.waitForFunction(homeState, { forum, avatar, afterHover }, { timeout: 6000 });
    return state.jsonValue();
  };
  try {
    let state = await readState(false);
    if (state === 'CHECK_MENU' && home()) {
      await page.locator(avatar + ':visible').hover({ timeout: 3000 });
      state = await readState(true);
    }
    return home() ? state : 'UNCONFIRMED';
  } catch (error) {
    if (error.name !== 'TimeoutError') throw error;
    return 'UNCONFIRMED';
  }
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
      if (url.pathname !== '/' || await page.locator('.vcode_wrap, #vcode-dialog, iframe[src*="captcha"]').count()) return 'VERIFICATION_REQUIRED';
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
      const hasProfile = (await fs.stat(path.join(profile, 'Default')).catch(() => null))?.isDirectory();
      const context = await launch(profile);
      attempt.context = context;
      attempt.stop.signal.throwIfAborted();
      const page = await context.newPage();
      if (hasProfile) {
        const home = await page.goto(forum + '/', { waitUntil: 'domcontentloaded', timeout: 12000 });
        status = await checkTieba(page, home);
        if (status !== 'NOT_LOGGED_IN') return;
        attempt.stop.signal.throwIfAborted();
      }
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
