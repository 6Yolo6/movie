const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const script = fs.readFileSync(path.join(__dirname, '..', 'patch-openclaw-qqbot-gying.ps1'), 'utf8');
const helper = script.match(/\$desiredHelper = @'\r?\n([\s\S]*?)\r?\n'@/)[1];
const gatewayLine = script.match(/\$gyingMovieSearchCommandLine = '([^\r\n]+)'/)[1];
const groupGateLine = script.match(/\$groupGate = '([^\r\n]+)'/)[1];
function installerLine(name) {
  return script.split(/\r?\n/).find(line => line.startsWith('$' + name + " = '")).split("'")[1];
}
const route = [gatewayLine, installerLine('gyingSearchStartCommandLine'), installerLine('mentionLine'),
  'function accepts(msg) { const content = msg.content;', groupGateLine, 'return true; }'].join('\n');
function load(overrides = {}) {
  return vm.runInNewContext(helper + '\n' + route
    + '\n({ extractGyingTextCommand, isGyingMovieSearchCommand, isGyingSearchStartCommand, accepts, runGyingMovieSearch })', {
    URL, console, process: { env: {} }, isAdminSlashCommand: () => false, ...overrides,
  });
}

test('bare resource commands reach both command routing layers', () => {
  const api = load();
  for (const text of ['资源', '更多', '  资源  ', '资源\u3000']) {
    assert.equal(api.extractGyingTextCommand(text), text.trim());
    assert.equal(api.isGyingMovieSearchCommand(text), true);
  }
});

test('provider filters, count compatibility and candidate numbers are retained', () => {
  const api = load();
  for (const text of ['夸克', '迅雷', '网盘 夸克', '资源 1', '资源10条', '更多 2 个', '1', '10']) {
    assert.equal(api.extractGyingTextCommand(text), text);
    assert.equal(api.isGyingMovieSearchCommand(text), true);
  }
  assert.equal(api.extractGyingTextCommand('搜 测试影片'), '测试影片');
  assert.equal(api.extractGyingTextCommand('找测试影片'), '测试影片');
});

test('short unmentioned text stays outside the gateway while an addressed title reaches movie search', () => {
  const api = load();
  for (const text of ['资源不足', '资源 100', '11', '你好']) {
    assert.equal(api.extractGyingTextCommand(text), "自然语言：" + text);
    assert.equal(api.isGyingMovieSearchCommand(text), false);
  }
  // matchSlashCommand dispatches slash commands before calling the text helper.
  // The helper alone does not enforce slash-command authorization.
  for (const text of ['/approve', '/stop', '/config']) {
    assert.equal(api.isGyingMovieSearchCommand(text), false);
  }
  const longChat = '你好'.repeat(41);
  assert.equal(api.extractGyingTextCommand(longChat), null);
  assert.equal(api.isGyingMovieSearchCommand(longChat), false);
  assert.equal(api.extractGyingTextCommand('考公 行测'), '考公 行测');
  assert.equal(api.extractGyingTextCommand('电子书 红楼梦'), '电子书 红楼梦');
});

test('all installer helper copies accept a bare resource command', () => {
  const lines = [...script.matchAll(/const resourcePreferencePattern = (\/\^.*?\$\/iu);/g)];
  assert.equal(lines.length, 1);
  for (const [, literal] of lines) {
    const pattern = vm.runInNewContext(literal);
    assert.equal(pattern.test('资源'), true);
    assert.equal(pattern.test('更多'), true);
    assert.equal(pattern.test('资源9条'), true);
    assert.equal(pattern.test('资源不足'), false);
  }
});

test('library search and bare continuation use the same backend conversation identity', async () => {
  const calls = [];
  const api = load({ fetch: async (url, options) => {
    calls.push({ url: new URL(url), options });
    return { ok: true, text: async () => JSON.stringify({ reply: calls.length === 1 ? '库内网盘资源' : '其他版本候选' }) };
  } });
  const context = { senderId: 'qq-fixture-user', accountConfig: { gyingSearchUrl: 'http://localhost.test/api/qq-bot/search-reply' } };
  assert.equal(await api.runGyingMovieSearch(context, api.extractGyingTextCommand('搜 测试影片')), '库内网盘资源');
  assert.equal(await api.runGyingMovieSearch(context, api.extractGyingTextCommand('资源')), '其他版本候选');
  assert.deepEqual(calls.map(call => call.url.searchParams.get('keyword')), ['测试影片', '资源']);
  assert.deepEqual(calls.map(call => call.url.searchParams.get('userKey')), ['qq-fixture-user', 'qq-fixture-user']);
});

test('expired backend context is returned rather than silently dropping the command', async () => {
  const api = load({ fetch: async () => ({ ok: true, text: async () => JSON.stringify({ reply: '当前没有可继续选择的影片，请先发送“搜 片名”。' }) }) });
  const result = await api.runGyingMovieSearch({ senderId: 'qq-fixture-user', accountConfig: {
    gyingSearchUrl: 'http://localhost.test/api/qq-bot/search-reply',
  } }, api.extractGyingTextCommand('资源'));
  assert.match(result, /请先发送/);
});

test('group routes require a mention for every new search, with or without a prefix', () => {
  const api = load();
  for (const content of ['星际穿越', '搜 星际穿越', '找片名', '/movie 星际穿越', '资料 Python',
          '考公 行测', '考研 数学', '电子书 红楼梦', '#资料：Python']) {
    assert.ok(!api.accepts({type: 'group', content}));
    assert.ok(api.accepts({type: 'group', content, eventType: 'GROUP_AT_MESSAGE_CREATE'}));
    assert.ok(api.accepts({type: 'group', content, mentions: [{is_you: true}]}));
  }
  for (const content of ['考公 行测', '考研 数学', '电子书 红楼梦', '资料 Python']) {
    assert.equal(api.extractGyingTextCommand(content), content);
    assert.equal(api.isGyingSearchStartCommand(content), true);
  }
  assert.equal(api.extractGyingTextCommand('星际穿越'), '自然语言：星际穿越');
  assert.equal(api.extractGyingTextCommand('搜索 星际穿越'), '星际穿越');
  for (const content of ['1', '资源', '百度', '上页', '下一页', '上一页', 'next']) {
    assert.ok(api.accepts({type: 'group', content}));
    assert.equal(api.extractGyingTextCommand(content), content);
  }
});

test('silent backend result never becomes a chat message or delegate request', async () => {
  const calls = [];
  const api = load({fetch: async url => {
    calls.push(url.searchParams.get('keyword'));
    return {ok: true, text: async () => JSON.stringify({silent: true, reply: ''})};
  }});
  const context = {senderId: 'member', accountConfig: {gyingSearchUrl: 'http://localhost.test/search'}};
  const message = await api.runGyingMovieSearch(context, api.extractGyingTextCommand('你好'));
  assert.equal(message.gyingSilent, true);
  const continuation = await api.runGyingMovieSearch({...context, gyingContinuation: true}, '下一页');
  assert.equal(continuation.gyingSilent, true);
  assert.deepEqual(calls, ['自然语言：你好', '续选：下一页']);
  const handle = vm.runInNewContext('(reply) => { if (reply?.gyingSilent) return; return "send"; }');
  assert.equal(handle(message), undefined);
});

test('administrator commands require a configured identity and UTF-8 progress is preserved', async () => {
  const log = [];
  const block = script.match(/\$authorizationBlock = @'\r?\n([\s\S]*?)\r?\n'@/)[1];
  const api = vm.runInNewContext(block + '\n({isAdminCommandAuthorized, isAdminSlashCommand, sendUnauthorizedCommandReply})', {
    account: {config: {allowFrom: ['qqbot:member_fixture']}}, cfg: {commands: {ownerAllowFrom: ['123456']}},
    getAccessToken: async () => 'fixture', sendGroupMessage: async (_token, _group, text) => log.push(text),
  });
  assert.ok(api.isAdminCommandAuthorized({senderId: 'MEMBER_FIXTURE'}));
  assert.ok(api.isAdminCommandAuthorized({senderId: '123456'}));
  assert.equal(api.isAdminCommandAuthorized({senderId: 'visitor'}), false);
  assert.ok(api.isAdminSlashCommand('/approve'));
  await api.sendUnauthorizedCommandReply({type: 'group', senderId: 'visitor', groupOpenid: 'group'});
  assert.deepEqual(log, ['<@visitor> 无权执行管理命令。']);
  const progress = script.match(/\$progressTextBlock = @'\r?\n([\s\S]*?)\r?\n'@/)[1];
  assert.equal(vm.runInNewContext(progress + '\nprogressText', {msg: {type: 'group', senderId: 'member'}}),
    '<@member> 正在搜索资源，请稍后...');
});
