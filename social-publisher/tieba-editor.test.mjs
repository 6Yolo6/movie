import test from 'node:test';
import assert from 'node:assert/strict';
import { existsSync } from 'node:fs';
import { mkdtemp, mkdir, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { matchesTiebaDraftBody, publishTieba } from './tieba.mjs';

test('Quill may render existing spaces as NBSP without changing the draft', () => {
  const content = '首段 Example  文字\r\n\r\n末段\nhttps://example.invalid/fixture';
  const rendered = content.replaceAll('\r\n', '\n').replaceAll(' ', '\u00a0');
  assert.equal(matchesTiebaDraftBody(rendered, content, true), true);
  assert.equal(matchesTiebaDraftBody(rendered, content, false), false);
  assert.equal(matchesTiebaDraftBody(content, rendered, true), false);
  for (const changed of [
    rendered.replace('首段', '首'), rendered.replace('首段', '首段新增'),
    rendered.replace('\u00a0', ''), rendered.replace('\u00a0', '\u00a0\u00a0'),
    rendered.replace('/fixture', '/other'), rendered.replace('末段', '末\u200b段'),
    rendered.replace('\n\n', '\n'), rendered + ' ', '\ufeff' + rendered,
  ]) assert.equal(matchesTiebaDraftBody(changed, content, true), false);
});

const forum = '样例';
const fixture = `<!doctype html><meta charset="utf-8">
<div class="forum-name-main">样例</div>
<div class="top-bar-wrapper"><div class="user-or-login"><div class="user-avatar">user</div></div></div>
<div class="popover"><div class="menu-list">
  <div class="menu-item">个人主页</div><div class="menu-item">账号设置</div><div class="menu-item">退出登录</div>
</div></div>
<div class="forum-operate"><button class="operate-btn publish" onclick="panel.hidden=false">发贴</button></div>
<div class="publisher-container" hidden id="panel">
  <div class="search-warp"><span class="forum-name">样例</span></div>
  <div hidden class="form-thumbnail-wrap"><input type="file" class="input-uploadimg" accept="image/jpeg"
    onchange="fetch('/wrong-cover')"></div>
  <div class="image-post">
    <div class="post-title"><div data-placeholder="必填，请输入贴子标题(5-31个字)" contenteditable="true" class="ql-editor"></div></div>
    <div class="post-editor-content"><div id="editor" contenteditable="true" class="ql-editor"></div></div>
    <div class="action-buttons"><button class="action-btn" onclick="pick()">图片</button></div>
  </div>
  <div class="issue-btn" role="button" onclick="publish()">发布</div>
</div>
<script>
function publish() {
  const heading = document.querySelector('.post-title .ql-editor').innerText;
  if (heading.length >= 5 && heading.length <= 31) fetch('/c/c/thread/add_pc',{method:'POST', body:heading});
}
editor.oninput = event => {
  const lines = [...editor.childNodes].map(node => node.textContent);
  editor.replaceChildren(...lines.map(line => {
    const p = document.createElement('p');
    if (line) p.textContent = line;
    else p.append(document.createElement('br'));
    return p;
  }));
  if (event.inputType === 'insertParagraph') window.getSelection().collapse(editor.lastElementChild, 0);
};
function pick() {
  const file = document.createElement('input');
  file.type = 'file';
  file.accept = 'image/jpeg,image/png';
  file.onchange = async () => {
    const result = await fetch('/c/s/uploadPicture_pc', {method:'POST', body:await file.files[0].text()});
    const data = await result.json();
    // Restore the paragraph HTML as Quill does when rendering existing spaces.
    editor.innerHTML = editor.innerHTML.replaceAll(' ', '&nbsp;');
    if (data.mutate === 'body') editor.firstElementChild.textContent = 'changed';
    if (data.mutate === 'title') document.querySelector('.post-title .ql-editor').textContent = 'changed';
    if (data.mutate === 'forum') document.querySelector('.forum-name').textContent = '其他';
    if (data.mutate === 'url') history.replaceState(null, '', '#changed');
    if (data.mutate === 'disabled') document.querySelector('.issue-btn').setAttribute('aria-disabled', 'true');
    const widget = document.createElement('div');
    widget.className = 'tb-plugin-image';
    widget.contentEditable = false;
    widget.innerHTML = '<img class="tb-plugin-image__img" src="http://tiebapic.baidu.com/test.png">';
    // The image can finish loading while the inline upload and its Quill guards are still present.
    const slot = editor.lastElementChild;
    if (slot.innerHTML !== '<br>') throw new Error('Missing dedicated picture paragraph');
    widget.firstElementChild.onload = () => {
      requestAnimationFrame(() => requestAnimationFrame(() => {
        slot.replaceWith(widget.cloneNode(true));
        editor.insertAdjacentHTML('beforeend', '<p><br></p>');
      }));
    };
    slot.replaceChildren('\\ufeff', widget, '\\ufeff');
  };
  file.click();
}
</script>`;

test('modern Tieba uses the post chooser and verifies both the upload receipt and original paragraphs',
  { skip: !existsSync('/usr/bin/chromium'), timeout: 120000 }, async t => {
    const { chromium } = await import('playwright-core');
    const root = await mkdtemp(join(tmpdir(), 'tieba-editor-'));
    t.after(() => rm(root, { recursive: true, force: true }));
    await mkdir(join(root, 'default', 'Default'), { recursive: true });
    const poster = join(root, 'poster.jpg');
    await writeFile(poster, 'fixture');
    const launch = chromium.launchPersistentContext.bind(chromium);
    let receipt, sentTitle, editorPage, uploads = 0, sends = 0, claims = 0, wrongCover = 0;
    t.mock.method(chromium, 'launchPersistentContext', async (...args) => {
      const context = await launch(...args);
      context.on('page', page => { editorPage = page; });
      await context.route('**/*', async route => {
        const req = route.request();
        const url = new URL(req.url());
        if (url.pathname === '/f') return route.fulfill({ contentType: 'text/html', body: fixture });
        if (url.pathname === '/wrong-cover') wrongCover++;
        if (url.pathname === '/test.png') {
          return route.fulfill({ contentType: 'image/svg+xml',
            body: '<svg xmlns="http://www.w3.org/2000/svg" width="8" height="9"></svg>' });
        }
        if (req.method() === 'POST' && url.pathname === '/c/s/uploadPicture_pc') {
          uploads++;
          return route.fulfill({ json: receipt });
        }
        if (req.method() === 'POST' && url.pathname === '/c/c/thread/add_pc') {
          sentTitle = req.postData();
          sends++;
          return route.fulfill({ json: { error_code: 0, data: { tid: '4321' } } });
        }
        return route.abort();
      });
      return context;
    });
    const resourceUrl = 'https://pan.quark.cn/s/Test_only';
    const body = '标题\n正文 Example\n\n保留空行\n' + resourceUrl;
    const run = (mutateDuringCheck, content = body) => publishTieba({ title: '四字片名', release_year: 2025,
      target_ref: forum, account_key: 'default', enabled: 1, target_platform: 'TIEBA', resource_url: resourceUrl }, content, {
      env: { TIEBA_ENABLED: 'true', TIEBA_FORUM: forum, TIEBA_ACCOUNTS_ROOT: root },
      confirmedForum: forum, checkInterval: async () => ({ status: 'CLEAR' }),
      checkShare: async () => {
        if (mutateDuringCheck) await editorPage.evaluate(mutateDuringCheck, resourceUrl);
        return 'AVAILABLE';
      },
      prepareMedia: async () => poster, beforeSend: async () => { claims++; },
    });
    receipt = { error_code: '0', picId: 'fixture' };
    assert.equal((await run()).externalUrl, 'https://tieba.baidu.com/p/4321');
    assert.equal(sentTitle, '四字片名（2025）');
    assert.deepEqual([claims, sends, uploads, wrongCover], [1, 1, 1, 0]);
    for (receipt of [{ error_code: '4', picId: 'fixture' }, { error_code: 0 }]) {
      await assert.rejects(run(), /正文海报上传失败.*尚未提交/);
    }
    for (const [mutate, reason] of [
      ['body', /正文不一致/], ['title', /标题不一致/], ['forum', /目标吧不一致/],
      ['url', /吧页地址已变化/], ['disabled', /发布按钮不可用/],
    ]) {
      receipt = { error_code: 0, picId: 'fixture', mutate };
      await assert.rejects(run(), reason);
    }
    receipt = { error_code: '0', picId: 'fixture' };
    await assert.rejects(run(() => {
      document.querySelector('#editor p').textContent = '旧草稿';
    }), /正文不一致/);
    await assert.rejects(run(url => {
      const anchor = document.createElement('a');
      anchor.textContent = url;
      anchor.href = url + '_replaced';
      const link = [...document.querySelectorAll('#editor p')].find(p => p.textContent === url);
      link.replaceChildren(anchor);
    }), /分享链接地址不一致/);
    await assert.rejects(run(() => {
      document.querySelector('.forum-name').textContent = '其他';
    }), /目标吧不一致/);
    const short = '样片示例03（2026）\n电影\n' + '文'.repeat(40) + '\n' + resourceUrl;
    assert.equal((await run(null, short)).externalUrl, 'https://tieba.baidu.com/p/4321');
    await assert.rejects(run(() => {
      document.querySelector('#editor .tb-plugin-image').remove();
      document.querySelector('#editor p:last-child').remove();
    }), /正文海报已变化/);
    await assert.rejects(run(() => {
      document.querySelector('#editor p:nth-child(5)').textContent = '提取码：Test';
    }, short + '\n提取码：Ab42'), error => {
      assert.match(error.message, /提交前正文不一致，原文\/读取段数 5\/5，第 5 段长度 8\/8/);
      assert.doesNotMatch(error.message, /Ab42|Test|https|样片/);
      return true;
    });
    assert.deepEqual([claims, sends, uploads, wrongCover], [2, 2, 14, 0]);
  });
