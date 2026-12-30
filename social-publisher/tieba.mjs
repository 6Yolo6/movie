import { stat } from 'node:fs/promises';
import path from 'node:path';

const forumPattern = /^[\p{L}\p{N}_-]{1,30}$/u;
const origin = 'https://tieba.baidu.com';
let busy = false;
export function acquireTiebaProfile() {
  if (busy) return null;
  busy = true;
  return () => { busy = false; };
}

export function tiebaProfile(env) {
  return path.resolve(env.TIEBA_ACCOUNTS_ROOT || '/data/tieba-accounts', 'default');
}
export class TiebaUncertain extends Error {}

function config(env) {
  const forum = String(env.TIEBA_FORUM || '').trim();
  return { enabled: env.TIEBA_ENABLED === 'true', forum: forumPattern.test(forum) ? forum : '',
    profile: tiebaProfile(env) };
}

// The operator signs in using the official UI in a dedicated, persistent profile.
// Never create an empty profile during a health check or try to solve a challenge.
async function openForum({ profile, forum }, action) {
  if (!(await stat(path.join(profile, 'Default')).catch(() => null))?.isDirectory()) {
    throw new Error('Tieba login profile is not configured');
  }
  const { chromium } = await import('playwright-core');
  const context = await chromium.launchPersistentContext(profile, {
    executablePath: '/usr/bin/chromium', headless: true, timeout: 10000,
  });
  try {
    const page = await context.newPage();
    page.setDefaultTimeout(12000);
    const response = await page.goto(origin + '/f?kw=' + encodeURIComponent(forum), { waitUntil: 'domcontentloaded' });
    const url = new URL(page.url());
    if (!response?.ok() || url.origin !== origin || url.pathname !== '/f' || url.searchParams.get('kw') !== forum) {
      throw new TiebaUncertain('Tieba requires manual verification');
    }
    await page.waitForFunction(() => window.PageData?.user?.is_login != null || document.querySelector('.forum-name-main'), null, { timeout: 6000 });
    const state = await page.evaluate(() => ({
      loggedIn: Boolean(window.PageData?.user?.is_login === 1 || window.PageData?.user?.is_login === true),
      loggedOut: [0, false].includes(window.PageData?.user?.is_login),
      name: window.PageData?.forum?.name,
      blocked: Boolean(document.querySelector('.vcode_wrap, #vcode-dialog, iframe[src*="captcha"]')),
    }));
    if (state.blocked) throw new TiebaUncertain('Tieba requires manual verification');
    const modern = !state.loggedIn && !state.loggedOut;
    const selected = page.locator('.publisher-container .search-warp .forum-name:visible');
    const matchesForum = async () => !modern || (await selected.innerText()).trim() === forum;
    if (modern) {
      const avatar = page.locator('.top-bar-wrapper .user-or-login .user-avatar:visible');
      const launch = page.locator('.forum-operate .operate-btn.publish:visible');
      await launch.waitFor({ timeout: 6000 });
      state.name = (await page.locator('.forum-name-main:visible').innerText()).trim();
      if (state.name !== forum || (await launch.innerText()).trim() !== '发贴') throw new Error('Forum not confirmed');
      if (!await avatar.isVisible()) return action({ loggedIn: false, allowed: false });
      await avatar.hover();
      const menu = page.locator('.popover .menu-list:visible');
      await menu.waitFor({ timeout: 3000 });
      const labels = (await menu.locator('.menu-item:visible').allInnerTexts()).map(label => label.trim());
      state.loggedIn = ['个人主页', '账号设置', '退出登录'].every(label => labels.includes(label));
      if (!state.loggedIn) throw new Error('Unverified Tieba login');
      await launch.click();
      await selected.waitFor({ timeout: 6000 });
      if (!await matchesForum() || await page.locator('.vcode_wrap, #vcode-dialog, iframe[src*="captcha"]').count()) {
        throw new TiebaUncertain('Tieba requires manual verification');
      }
    }
    const title = page.locator(modern ? '.publisher-container .post-title .ql-editor:visible'
      : '#tb_rich_poster .editor_title input, #tb_rich_poster input[name="title"]');
    const editor = page.locator(modern ? '.publisher-container .post-editor-content .ql-editor:visible' : '#ueditor_replace[contenteditable="true"]');
    const send = page.locator(modern ? '.publisher-container .issue-btn:visible' : '#tb_rich_poster .poster_submit, #tb_rich_poster .j_submit');
    const allowed = state.loggedIn && state.name === forum && await title.isVisible() && await title.isEditable()
      && await editor.isVisible() && await editor.isEditable() && await send.isVisible() && await send.isEnabled();
    return await action({ loggedIn: state.loggedIn, allowed,
      async prepare(subject, content, posterPath) {
        await title.fill(subject);
        await editor.fill(content);
        if (posterPath) {
          const file = page.locator(modern ? '.publisher-container input.input-uploadimg[accept*="image"]' : '#tb_rich_poster input[type=file][accept*="image"]');
          await file.setInputFiles(posterPath);
          const preview = modern ? page.locator('.publisher-container .tb-img-preview') : editor;
          await preview.locator('img[src^="https://"]').first().waitFor({ state: 'visible' });
        }
        if ((modern ? (await title.innerText()).trim() : await title.inputValue()) !== subject || (await editor.innerText()).trim() !== content.trim()
            || !await matchesForum()
            || page.url() !== url.href || !await send.isEnabled()) throw new Error('Tieba draft verification failed');
      },
      async submit() {
        const [receipt] = await Promise.all([
          page.waitForResponse(res => {
            const destination = new URL(res.url());
            return destination.origin === origin && destination.pathname === '/f/commit/thread/add'
              && res.request().method() === 'POST';
          }), send.click(),
        ]);
        const data = await receipt.json();
        return receipt.ok() && String(data?.no) === '0' ? data?.data?.tid : null;
      },
    });
  } finally {
    await context.close().catch(() => {});
  }
}

export async function tiebaHealth({ env = process.env, open = openForum } = {}) {
  const cfg = config(env);
  const base = { enabled: cfg.enabled, configured: !!(cfg.enabled && cfg.forum), ready: false,
    accountKey: 'default', forum: cfg.forum };
  if (!base.configured) return { ...base, status: cfg.enabled ? 'NOT_CONFIGURED' : 'DISABLED' };
  const release = acquireTiebaProfile();
  if (!release) return { ...base, status: 'BUSY' };
  try {
    return await open(cfg, async ({ loggedIn, allowed }) => ({ ...base, ready: loggedIn && allowed,
      authenticationRequired: !loggedIn, status: !loggedIn ? 'EXPIRED' : allowed ? 'READY' : 'DENIED' }));
  } catch (error) {
    return { ...base, status: error instanceof TiebaUncertain ? 'VERIFICATION_REQUIRED' : 'ERROR' };
  } finally { release(); }
}

export async function publishTieba(row, content, { confirmedForum, beforeSend, prepareMedia, checkInterval,
  env = process.env, open = openForum }) {
  const cfg = config(env);
  if (!cfg.enabled || !cfg.forum || cfg.forum !== row.target_ref || cfg.forum !== confirmedForum
      || row.account_key !== 'default' || !row.enabled || row.target_platform !== 'TIEBA') {
    throw new Error('Tieba requires an enabled, confirmed forum');
  }
  const subject = String(row.title || '').trim();
  if (!subject || /[\r\n]/.test(subject) || [...subject].length > 30 || !content.trim() || [...content].length > 2000) {
    throw new Error('Tieba title or body length invalid');
  }
  const release = acquireTiebaProfile();
  if (!release) throw new Error('Tieba profile busy');
  try {
    await checkInterval();
    return await open(cfg, async session => {
      if (!session.loggedIn || !session.allowed) throw new Error('Tieba login or posting permission required');
      const poster = await prepareMedia();
      await session.prepare(subject, content, poster);
      await beforeSend();
      const tid = await session.submit();
      if (!/^[1-9]\d{0,19}$/.test(String(tid))) throw new TiebaUncertain('Unconfirmed Tieba receipt');
      return { externalUrl: origin + '/p/' + tid };
    });
  } catch (error) {
    if (error instanceof TiebaUncertain || /timeout|timed out|captcha|verification required|net::/i.test(error.message)) {
      throw new TiebaUncertain('Verify Tieba manually');
    }
    throw new Error('Tieba preparation or submission failed. Check login, permission, media and cooldown.');
  } finally { release(); }
}
