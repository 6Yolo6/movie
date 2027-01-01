const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const ts = require('../../frontend/node_modules/typescript');
const source = fs.readFileSync(path.resolve(__dirname, '../../frontend/src/lib/resourceSearch.ts'), 'utf8');
const exportsObject = {};
vm.runInNewContext(ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020 } }).outputText,
    { exports: exportsObject, URL });
const { parseSearchReply, safeSearchLinks, readSearchHistory } = exportsObject;

test('material choices submit the displayed number with a drive badge', () => {
    const reply = '请选择资源（资料候选，回复序号后转存）：\n1. 考研政治讲义.pdf [夸克]\n2. 考研政治真题.pdf [百度]\n\n候选自首次展示起保留 5 分钟，仅转存选中的资料。';
    const result = parseSearchReply(reply);
    assert.equal(result.hasChoices, true);
    assert.deepEqual(Array.from(result.parts).filter(p => p.type === 'choice').map(p => [p.command, p.title, p.badge]),
        [['1', '考研政治讲义.pdf', '夸克'], ['2', '考研政治真题.pdf', '百度']]);
    const filtered = parseSearchReply(reply.replace('1. 考研政治讲义.pdf [夸克]\n', ''));
    assert.equal(filtered.parts.find(p => p.type === 'choice').command, '2');
});

test('movie suggestions become exact numbered commands', () => {
    const result = parseSearchReply('请选择要搜索的影片：\n1. 电影 测试 (2024) [GYING]\n2. 剧集 测试 (2025)\n\n直接回复序号即可，例如：1');
    const choices = result.parts.filter(x => x.type === 'choice');
    assert.equal(choices.length, 2); assert.equal(choices[1].command, '2');
    assert.equal(choices[0].badge, 'GYING'); assert.equal(choices[0].kind, 'movie');
});
test('resource pagination uses page-local numbers and preserves metadata', () => {
    const result = parseSearchReply('片名：测试\n简介：内容\n\n请选择资源（回复序号后再返回对应资源）：\n1. 测试 4K [夸克]\n2. 测试 1080P [迅雷]\n\n还可以继续选择其他资源：回复当前页序号 1-2；当前第 2/3 页，可回复“下一页”或“上一页”翻页');
    assert.equal(result.page.current, 2); assert.equal(result.page.total, 3);
    assert.equal(result.parts.filter(x => x.type === 'choice')[1].command, '2');
    assert.ok(result.parts.some(x => x.type === 'text' && x.text.includes('简介：内容')));
});
test('owned URLs are hidden, only explicit resource section becomes clickable', () => {
    const result = parseSearchReply('资源库已有资源（可直接使用）：\n- 测试\nhttps://pan.quark.cn/s/fixture\n\n如需其他版本或网盘，请继续回复下面的资源序号：\n1. 其他版本 [夸克]');
    assert.equal(result.parts.filter(x => x.type === 'choice').length, 1);
    assert.ok(result.parts.every(x => x.type !== 'text' || !x.text.includes('https://')));
});
test('post-transfer continuation never invents buttons from stale candidate numbers', () => {
    const result = parseSearchReply('已选择资源：测试\nhttps://pan.quark.cn/s/fixture\n\n还可以继续选择其他资源：回复当前页序号 1-9');
    assert.equal(result.hasMoreResources, true); assert.equal(result.hasChoices, false);
});
test('remaining resource buttons keep the original numbers after a middle selection', () => {
    const result = parseSearchReply('已选择资源：版本3\nhttps://pan.quark.cn/s/selected\n\n剩余候选编号保持不变。\n请选择资源（回复当前页序号）：\n1. 版本1 [夸克]\n2. 版本2 [夸克]\n4. 版本4 [迅雷]\n5. 版本5 [百度]\n6. 版本6 [百度]\n\n还可以继续选择其他资源：回复当前页序号 1、2、4、5、6；当前第 1/2 页，可回复“下一页”或“上一页”翻页');
    const choices = result.parts.filter(part => part.type === 'choice');
    assert.equal(choices.map(choice => choice.command).join(','), '1,2,4,5,6');
    assert.equal(choices.find(choice => choice.title === '版本4').command, '4');
    assert.equal(result.hasMoreResources, false);
    assert.equal(result.page.current, 1);
    assert.equal(result.page.total, 2);
});
test('arbitrary lists and unrelated paragraphs are not executable commands', () => {
    assert.equal(parseSearchReply('操作提示：\n1. 不要重复转存').hasChoices, false);
    const result = parseSearchReply('请选择资源（回复当前页序号）：\n1. 测试 [夸克]\n\n2. 后续说明');
    assert.equal(result.parts.filter(x => x.type === 'choice').length, 1);
});
test('unsafe links and duplicates are dropped', () => {
    const result = safeSearchLinks([{url:'javascript:alert(1)'},{url:'data:text/html,unsafe'},
        {url:'https://pan.quark.cn/s/fixture',name:'资源链接 1'},{url:'https://pan.quark.cn/s/fixture'}]);
    assert.equal(result.length, 1); assert.equal(result[0].name, '夸克分享');
});
test('history parsing rejects corrupt storage and limits retained turns', () => {
    assert.equal(readSearchHistory('{broken').length, 0);
    const turns = Array.from({length:30}, (_,i)=>({id:`job-${i}`,command:'测试',label:'测试',status:'done',reply:'回复',links:[],createdAt:i}));
    const result = readSearchHistory(JSON.stringify(turns));
    assert.equal(result.length, 20); assert.equal(result[0].id, 'job-10');
    assert.equal(readSearchHistory(JSON.stringify([{id:'invalid'}])).length, 0);
});

test('library-first reply offers explicit external search and removes all resource URLs', () => {
    const result = parseSearchReply('资源库已有资源（优先展示，无需重新搜索或转存）：\n- 人工分享\nhttps://pan.quark.cn/s/fixture\n提取码：1234\n磁力 magnet:?xt=urn:btih:fixture\n需要其他版本或网盘，可点击“搜索其他资源”继续。');
    assert.equal(result.libraryFirst, true); assert.equal(result.hasMoreResources, true);
    assert.equal(result.hasChoices, false); assert.equal(result.page, null);
    const text = result.parts.map(x => x.text || x.title).join('');
    assert.ok(!text.includes('https://') && !text.includes('magnet:'));
    assert.ok(text.includes('1234'));
});

test('classifies magnets by protocol and preserves torrent archive metadata across history', () => {
    const links = safeSearchLinks([
        {url:'magnet:?xt=urn:btih:fixture',name:'磁力',type:'DISK'},
        {url:'https://pan.xunlei.com/s/torrent',name:'种子归档',type:'TORRENT'},
        {url:'https://pan.quark.cn/s/video',name:'正片',type:'DISK'},
    ]);
    assert.equal(links[0].type, 'MAGNET');
    assert.equal(links[1].type, 'TORRENT');
    assert.equal(links[2].type, 'DISK');
    const history = readSearchHistory(JSON.stringify([{id:'mixed',command:'片名',label:'片名',status:'done',reply:'回复',links,createdAt:1}]));
    assert.equal(history[0].links[1].type, 'TORRENT');
});

test('Baidu resources preserve case-sensitive short codes, archive type and provider badge', () => {
    const url = 'https://pan.baidu.com/s/1CaseSensitiveFixture?pwd=a1B2';
    const links = safeSearchLinks([{url, name:'资源链接 1', type:'TORRENT'}]);
    assert.equal(links[0].name, '百度网盘分享');
    assert.equal(links[0].url, url);
    assert.equal(links[0].type, 'TORRENT');
    const choices = parseSearchReply('请选择资源（回复当前页序号）：\n1. 测试影片 1080P [百度]').parts.filter(x => x.type === 'choice');
    assert.equal(choices[0].command, '1');
    assert.equal(choices[0].badge, '百度');
    const history = readSearchHistory(JSON.stringify([{id:'baidu',command:'百度',label:'百度资源',status:'done',reply:'约10分钟后清理',links,createdAt:1}]));
    assert.equal(history[0].links[0].url, url);
    assert.equal(history[0].links[0].type, 'TORRENT');
});

test('material expiration clears links, QR inputs and extraction codes once, including after refresh', () => {
    const url = 'https://pan.baidu.com/s/1owned?pwd=abcd';
    const turn = {id: 'doc', command: '资料 Python', label: '资料 Python', status: 'done',
        reply: url + '\n提取码：abcd', links: [{url}], createdAt: 500, expiresAt: 1000};
    const { expireSearchTurn } = exportsObject;
    assert.equal(expireSearchTurn(turn, 999), turn);
    const expired = expireSearchTurn(turn, 1000);
    assert.equal(expired.links.length, 0);
    assert.match(expired.reply, /已到期/);
    assert.equal(expireSearchTurn(expired, 1001), expired);
    assert.doesNotMatch(JSON.stringify(readSearchHistory(JSON.stringify([turn]))), /abcd|1owned/);
});

test('magnet search accepts native BTIH versions, removes duplicate hashes and never offers a transfer', () => {
    const prefix = 'magnet:?xt=urn:btih:';
    const hash = 'a0'.repeat(20);
    const base32 = 'ABZ2'.repeat(8);
    const links = safeSearchLinks([
        { url: prefix + hash + '&dn=film' }, { url: prefix + hash.toUpperCase() },
        { url: prefix + base32 }, { url: prefix + hash + 'AA' }, { url: prefix + '0'.repeat(32) },
        { url: prefix + 'b'.repeat(40) + '&dn=foo\nbar' }, { url: 'https://example.invalid/file', type: 'MAGNET' },
    ], 'MAGNET');
    assert.deepEqual(Array.from(links, link => link.url), [prefix + hash + '&dn=film', prefix + base32]);
    const movie = parseSearchReply('请选择要搜索的影片：\n1. 电影 样片 (2025)', 'MAGNET');
    assert.ok(movie.parts.some(p => p.type === 'choice' && p.kind === 'movie'));
    const resource = parseSearchReply('请选择资源（回复当前页序号）：\n1. 版本1 [夸克]\n还可以继续选择其他资源：回复当前页序号 1；当前第 1/2 页', 'MAGNET');
    assert.equal(resource.hasChoices, false);
    assert.equal(resource.hasMoreResources, false);
    assert.equal(resource.page, null);
});

test('legacy history resumes as disk and magnet history retains only valid page data and links', () => {
    const old = { id: 'disk', command: '样片', label: '样片', status: 'pending', reply: '', createdAt: 1,
        links: [{ url: 'https://example.invalid/drive' }] };
    const recent = { ...old, id: 'magnet', mode: 'MAGNET', status: 'done', current: 2, pages: 3,
        links: [...old.links, { url: 'magnet:?xt=urn:btih:' + 'a'.repeat(40) }] };
    const items = readSearchHistory(JSON.stringify([old, recent, { ...recent, id: 'bad', current: 4 }, { ...old, mode: 'INVALID' }]));
    assert.equal(items.length, 3);
    assert.equal(items[0].mode, 'DISK');
    assert.equal(items[0].status, 'pending');
    assert.equal(items[1].mode, 'MAGNET');
    assert.equal(items[1].current, 2);
    assert.equal(items[1].pages, 3);
    assert.deepEqual(Array.from(items[1].links, link => link.type), ['MAGNET']);
    assert.equal(items[2].current, undefined);
});
