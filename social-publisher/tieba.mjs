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
class TiebaBlocked extends Error {}

function requireClearGate(gate) {
  if (gate?.status === 'CLEAR') return;
  if (gate?.status === 'UNKNOWN') throw new TiebaBlocked('贴吧记录 #' + gate.logId + ' 发布结果未确认，请人工核实');
  if (gate?.status === 'PREPARING' || gate?.status === 'PUBLISHING') {
    throw new TiebaBlocked('贴吧记录 #' + gate.logId + ' 正在处理，请等待完成');
  }
  if (gate?.status === 'COOLDOWN') {
    throw new TiebaBlocked('贴吧处于一小时冷却期，约 ' + Math.ceil(gate.retryAfterSeconds / 60) + ' 分钟后可发布');
  }
  throw new TiebaBlocked('无法核对贴吧发布记录，尚未提交帖子');
}

const modernPost = '/c/c/thread/add_pc';
const legacyPost = '/f/commit/thread/add';
export function isThreadResponse(response) {
  const url = new URL(response.url());
  return url.origin === origin && [modernPost, legacyPost].includes(url.pathname)
    && response.request().method() === 'POST';
}

export async function threadReceipt(response) {
  if (!isThreadResponse(response) || !response.ok()) return null;
  const body = await response.json();
  const modern = new URL(response.url()).pathname === modernPost;
  const codes = [body?.no, body?.error_code, body?.errno, body?.error?.code].filter(v => v !== undefined);
  if (!codes.length || codes.some(v => v !== 0 && v !== '0') || (!modern && body.no === undefined)
      || body?.success === false || (body?.error && body.error.code === undefined && body.error !== '0')
      || [body?.need_vcode, body?.data?.need_vcode, body?.anti?.need_vcode].some(v => v === true || v === 1 || v === '1')) return null;
  const ids = modern ? [body?.thread_id, body?.tid, body?.data?.thread_id, body?.data?.tid,
    body?.info?.thread_id, body?.info?.tid] : [body?.data?.tid];
  const present = ids.filter(v => v !== undefined);
  if (!present.length || present.some(v => (typeof v !== 'string' && !Number.isSafeInteger(v))
      || !/^[1-9]\d{0,19}$/.test(String(v)) || String(v) !== String(present[0]))) return null;
  return String(present[0]);
}

// The persistent file input on the current page belongs to the hidden video cover form.
// The post toolbar creates a separate, transient chooser and inserts the image into Quill.
function isPictureResponse(response) {
  const url = new URL(response.url());
  return url.origin === origin && url.pathname === '/c/s/uploadPicture_pc'
    && response.request().method() === 'POST';
}

function separatePictureParagraph(element) {
  const tail = element.lastChild;
  const caret = window.getSelection();
  return tail?.nodeName === 'P' && tail.childNodes.length === 1 && tail.firstChild.nodeName === 'BR'
    && caret?.isCollapsed && tail.contains(caret.focusNode);
}

// The preview can load before Quill moves the inline upload out of its paragraph.
// Check the live block, since the original image node may be replaced during that redraw.
function postImageSource(element) {
  const blocks = element.querySelectorAll('.tb-plugin-image');
  const block = blocks[0];
  if (blocks.length !== 1 || block.parentNode !== element || element.querySelector('.image-uploading')) return null;
  const tail = block.nextSibling;
  if (tail && (tail.nextSibling || tail.nodeName !== 'P' || tail.childNodes.length !== 1 || tail.firstChild.nodeName !== 'BR')) return null;
  const images = block.querySelectorAll('img.tb-plugin-image__img');
  const image = images[0];
  return images.length === 1 && image.isConnected && /^https?:\/\//.test(image.src)
    && image.complete && image.naturalWidth > 0 && image.getClientRects().length > 0
    && getComputedStyle(image).visibility === 'visible' ? image.src : null;
}

async function attachPostImage(page, editor, posterPath, setStage) {
  setStage('正文图片选择');
  if (await editor.locator('.tb-plugin-image').count()) throw new Error('Unexpected image in draft');
  const button = page.locator('.publisher-container:visible .image-post .action-buttons .action-btn:visible')
    .filter({ hasText: /^\s*图片\s*$/ });
  const [chooser] = await Promise.all([page.waitForEvent('filechooser'), button.click()]);
  const accept = await chooser.element().getAttribute('accept');
  if (!accept?.split(',').some(type => ['image/jpeg', 'image/*'].includes(type.trim().toLowerCase()))) {
    throw new Error('Unexpected file chooser');
  }

  setStage('正文海报上传');
  const [response] = await Promise.all([
    page.waitForResponse(isPictureResponse, { timeout: 30000 }), chooser.setFiles(posterPath),
  ]);
  const body = response.ok() ? await response.json() : null;
  if (![0, '0'].includes(body?.error_code) || typeof body?.picId !== 'string' || !body.picId.trim()
      || body.picId === '0' || body.success === false || [1, '1', true].includes(body.need_vcode)) {
    throw new Error('Tieba did not confirm the image upload');
  }

  setStage('正文海报预览核对');
  // Accept an HTTP thumbnail on HTTPS, but never a local blob preview.
  const source = await page.waitForFunction(postImageSource, await editor.elementHandle(), { timeout: 15000 });
  return source.jsonValue();
}

// Chromium's innerText inserts two newlines between Quill paragraphs.
function postBody(element) {
  const nodes = [...element.childNodes].filter(node => !node.matches?.('.tb-plugin-image'));
  if (!nodes.every(node => node.nodeName === 'P')) return element.innerText;
  // Quill adds an empty paragraph for the caret after a final image.
  const tail = nodes.at(-1);
  if (tail?.previousElementSibling?.matches('.tb-plugin-image')
      && tail.childNodes.length === 1 && tail.firstChild.nodeName === 'BR') nodes.pop();
  return nodes.map(node => node.textContent).join('\n');
}

export function matchesTiebaDraftBody(body, content, modern) {
  const actual = body.replace(/\r\n?/g, '\n');
  const expected = content.replace(/\r\n?/g, '\n');
  if (!modern) return actual.trim() === expected.trim();
  // Quill's semantic HTML encodes ordinary spaces as &nbsp;. Only accept
  // that spelling at the exact position of a space in the original text.
  return actual.replaceAll('\u00a0', (space, index) => expected[index] === ' ' ? ' ' : space) === expected;
}

// Report the shape of the first difference without retaining the post, URL or extraction code.
function bodyDifference(body, content) {
  const actual = body.split(/\r\n?|\n/);
  const expected = content.split(/\r\n?|\n/);
  const first = expected.findIndex((line, i) => i >= actual.length || !matchesTiebaDraftBody(actual[i], line, true));
  const index = first < 0 ? expected.length : first;
  return '正文不一致，原文/读取段数 ' + expected.length + '/' + actual.length
    + '，第 ' + (index + 1) + ' 段长度 ' + (expected[index]?.length ?? 0) + '/' + (actual[index]?.length ?? 0);
}

function draftMismatch(reason) {
  throw new TiebaBlocked('贴吧草稿核对失败（' + reason + '），尚未提交帖子');
}

function requireDraftMatch(matches, reason) {
  if (!matches) draftMismatch(reason);
}

// The PC editor silently refuses to submit a title shorter than five characters.
// Keep the film name in the body and in the queue intact. Only qualify a short heading.
export function tiebaSubject(row) {
  const title = String(row.title || '').trim();
  if (!title || /[\r\n]/.test(title) || [...title].length > 31) throw new Error('Tieba title length invalid');
  if ([...title].length >= 5) return title;
  const year = String(row.release_year || '').trim();
  if (/^[12]\d{3}$/.test(year)) return title + '（' + year + '）';
  const type = ['tv', 'series', 'show', 'drama'].includes(String(row.media_type || '').toLowerCase()) ? '剧集' : '电影';
  return '《' + title + '》' + type + '推荐';
}

// Saved targets are never an allowlist. Each configured forum must pass its own editor check.
export function tiebaForums(env = process.env) {
  const primary = String(env.TIEBA_FORUM || '').trim();
  if (!forumPattern.test(primary)) return [];
  const extra = String(env.TIEBA_ADDITIONAL_FORUMS || '').split(',').map(name => name.trim());
  return [...new Set([primary, ...extra.filter(name => forumPattern.test(name))])];
}

export function configuredForum(name, env = process.env) {
  return tiebaForums(env).includes(name) ? name : '';
}

function config(env, name) {
  return { enabled: env.TIEBA_ENABLED === 'true', forum: configuredForum(name, env),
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
    const matchesForum = async () => modern ? (await selected.innerText()).trim() === forum
      : await page.evaluate(() => window.PageData?.forum?.name) === forum;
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
    const verifyText = async (subject, content, phase = '') => {
      const heading = modern ? (await title.innerText()).trim() : await title.inputValue();
      requireDraftMatch(heading === subject, phase + '标题不一致');
      const body = modern ? await editor.evaluate(postBody) : await editor.innerText();
      if (!matchesTiebaDraftBody(body, content, modern)) {
        draftMismatch(phase + bodyDifference(body, content));
      }
    };
    let posterSource;
    const verifyDraft = async (subject, content, resourceUrl) => {
      await verifyText(subject, content, resourceUrl ? '提交前' : '');
      if (posterSource) {
        requireDraftMatch(await editor.evaluate(postImageSource) === posterSource, '正文海报已变化');
      }
      if (resourceUrl) {
        const matches = await editor.locator('a').evaluateAll((anchors, url) => anchors.every(anchor =>
          !anchor.textContent.includes(url) || anchor.href === new URL(url).href), resourceUrl);
        requireDraftMatch(matches, '分享链接地址不一致');
      }
      requireDraftMatch(await matchesForum(), '目标吧不一致');
      requireDraftMatch(page.url() === url.href, '吧页地址已变化');
      requireDraftMatch(await send.isVisible() && await send.isEnabled(), '发布按钮不可用');
    };
    return await action({ loggedIn: state.loggedIn, allowed, verifyDraft,
      async prepare(subject, content, posterPath, setStage) {
        setStage('标题填写');
        // Check the active editor contract before uploading a poster or claiming a send.
        if (modern) {
          const hint = await title.getAttribute('data-placeholder');
          const range = hint?.match(/(\d+)\s*[-~至]\s*(\d+)\s*个字/);
          if (range && ([...subject].length < Number(range[1]) || [...subject].length > Number(range[2]))) {
            throw new Error('Tieba editor title limits changed');
          }
        }
        await title.fill(subject);
        setStage('正文填写');
        await editor.fill(content);
        if (posterPath) await verifyText(subject, content, '配图前');
        if (posterPath && modern) {
          // Keep the temporary inline upload and its zero-width guards out of the last text/link.
          setStage('正文配图段落');
          await editor.press('Control+End');
          await editor.press('Enter');
          requireDraftMatch(await editor.evaluate(separatePictureParagraph), '未定位到独立配图段落');
          await verifyText(subject, content + '\n', '配图前');
          posterSource = await attachPostImage(page, editor, posterPath, setStage);
        } else if (posterPath) {
          setStage('旧版海报上传');
          await page.locator('#tb_rich_poster input[type=file][accept*="image"]').setInputFiles(posterPath);
          await editor.locator('img[src^="https://"]').first().waitFor({ state: 'visible' });
        }
        setStage('草稿核对');
        await verifyDraft(subject, content);
        setStage('发布按钮检查');
        await send.click({ trial: true });
      },
      async submit() {
        const [receipt] = await Promise.all([
          page.waitForResponse(isThreadResponse, { timeout: 30000 }), send.click(),
        ]);
        return threadReceipt(receipt);
      },
    });
  } finally {
    await context.close().catch(() => {});
  }
}

export async function tiebaHealth({ env = process.env, open = openForum, forum = tiebaForums(env)[0] } = {}) {
  const cfg = config(env, forum);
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

export async function tiebaForumsHealth(options = {}) {
  // One persistent browser profile, so never launch two forum checks concurrently.
  const forums = [];
  for (const forum of tiebaForums(options.env)) {
    forums.push(await tiebaHealth({ ...options, forum }));
  }
  return { ...(forums[0] ?? await tiebaHealth(options)), forums };
}

async function requireAvailableShare(checkShare) {
  let status;
  try {
    status = await checkShare();
  } catch {
    // Even a timeout here precedes the actual send and is safe to classify as preparation failure.
    status = 'INDETERMINATE';
  }
  if (status === 'AVAILABLE') return;
  const reason = status === 'CHANGED' ? '目标或资源已变化'
    : status === 'UNAVAILABLE' ? '分享链接已失效或没有可用视频' : '暂时无法核验分享链接';
  throw new TiebaBlocked(`贴吧${reason}，尚未提交帖子`);
}

export async function publishTieba(row, content, { confirmedForum, beforeSend, prepareMedia, checkInterval, checkShare,
  env = process.env, open = openForum }) {
  const cfg = config(env, confirmedForum);
  if (!cfg.enabled || !cfg.forum || cfg.forum !== row.target_ref || cfg.forum !== confirmedForum
      || row.account_key !== 'default' || !row.enabled || row.target_platform !== 'TIEBA') {
    throw new Error('Tieba requires an enabled, confirmed forum');
  }
  const subject = tiebaSubject(row);
  if (!content.trim() || [...content].length > 2000) {
    throw new Error('Tieba title or body length invalid');
  }
  const release = acquireTiebaProfile();
  if (!release) throw new Error('Tieba profile busy');
  let stage = '发布记录核对';
  try {
    requireClearGate(await checkInterval());
    stage = '登录和吧页检查';
    return await open(cfg, async session => {
      if (!session.loggedIn || !session.allowed) throw new Error('Tieba login or posting permission required');
      stage = '海报下载和转换';
      const poster = await prepareMedia();
      stage = '编辑器填写';
      await session.prepare(subject, content, poster, step => { stage = step; });
      await requireAvailableShare(checkShare);
      // The provider check can outlast an editor refresh or a restored draft.
      stage = '提交前草稿核对';
      await session.verifyDraft(subject, content, row.resource_url);
      stage = '发布目标和资源确认';
      await beforeSend(row);
      stage = null;
      const tid = await session.submit();
      if (!/^[1-9]\d{0,19}$/.test(String(tid))) throw new TiebaUncertain('Unconfirmed Tieba receipt');
      return { externalUrl: origin + '/p/' + tid };
    });
  } catch (error) {
    if (error instanceof TiebaBlocked) throw error;
    if (stage && !(error instanceof TiebaUncertain)
        && (error?.name === 'TimeoutError' || /net::ERR_/.test(error?.message))) {
      throw new Error('贴吧' + stage + '超时或网络异常，尚未提交帖子');
    }
    if (error instanceof TiebaUncertain || /timeout|timed out|captcha|verification required|net::/i.test(error.message)) {
      throw new TiebaUncertain('Verify Tieba manually');
    }
    if (stage) throw new Error('贴吧' + stage + '失败，尚未提交帖子');
    throw new TiebaUncertain('Unconfirmed Tieba submission');
  } finally { release(); }
}
