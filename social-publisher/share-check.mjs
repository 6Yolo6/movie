import { createHash } from 'node:crypto';

// Read only what an anonymous recipient of this exact link can see. Neither a valid token nor
// a directory count proves that any video files are still accessible.
const videoFile = /\.(mp4|mkv|avi|mov|flv|wmv|webm|m4v|ts|m2ts|iso|mpg|mpeg|mpe|vob|3gp|3g2|rm|rmvb|asf|ogv)$/i;
const shareUrl = /^https:\/\/pan\.(quark\.cn|xunlei\.com|baidu\.com)\/s\/([a-zA-Z0-9_-]+)(?:\?[^\s#]*)?(?:#[^\s#]*)?$/;
const hosts = { QUARK: 'quark.cn', XUNLEI: 'xunlei.com', BAIDU: 'baidu.com' };
const maxPages = 12;
const maxDepth = 6;
class Unavailable extends Error {}

function shareCode(row) {
  const codes = new Set();
  for (const [key, value] of new URL(row.resource_url).searchParams) {
    if (value && /^(pwd|pass_?code|password)$/i.test(key)) codes.add(value);
  }
  if (codes.size > 1) throw new Error('Ambiguous share code');
  const code = codes.size ? [...codes][0] : String(row.resource_code || '').trim();
  if (/^[a-z0-9]{4,8}$/i.test(code)) return code;
  if (codes.size) throw new Error('Invalid embedded code');
  return '';
}

function quarkResult(body) {
  if (body?.code === 0) return body.data;
  if (Number.isInteger(body?.code) && body.code > 0 && body.code !== 14001
      && /取消分享|分享已取消|分享已失效|链接已失效|分享不存在|分享已过期|已被删除|文件已删除/.test(body.message)) {
    throw new Unavailable();
  }
  throw new Error('Quark check inconclusive');
}

// Some providers include blocked or deleted entries in a successful directory listing.
function restricted(file) {
  return [file.ban, file.forbidden, file.trashed, file.is_deleted].some(flag =>
    flag != null && ![0, '0', false, 'false', ''].includes(flag));
}

async function quarkPages(id, code, read) {
  const base = 'https://drive-pc.quark.cn/1/clouddrive/share/sharepage/';
  const headers = { 'user-agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) quark-cloud-drive/3.14.2 Chrome/112.0.5615.165 Electron/24.1.3.8 Safari/537.36' };
  const token = quarkResult(await read(base + 'token?pr=ucpro&fr=pc', {
    method: 'POST', headers: { ...headers, 'content-type': 'application/json' },
    body: JSON.stringify({ pwd_id: id, passcode: code }),
  }));
  if (!token?.stoken) throw new Error('Quark token missing');
  return async (folder, page = 1) => {
    const params = new URLSearchParams({ pr: 'ucpro', fr: 'pc', pwd_id: id, stoken: token.stoken,
      pdir_fid: folder || '0', force: '0', _page: page, _size: 50 });
    const body = await read(base + 'detail?' + params, { headers });
    const { list } = quarkResult(body);
    const entries = list.map(file => {
      const folder = file.dir === true || String(file.file_type) === '0';
      const regular = file.file === true || String(file.file_type) === '1';
      if (folder === regular || restricted(file) || (file.status != null && String(file.status) !== '1')) {
        return null;
      }
      return { folder, id: file.fid, name: file.file_name, size: file.size };
    });
    // Quark can report a total including hidden files. Only inspect entries returned on the public pages.
    const total = body.metadata?._total ?? body.data.total;
    const more = total != null ? page * 50 < Number(total) : list.length === 50;
    return { entries, next: more ? page + 1 : null };
  };
}

// Use the existing drive client for Xunlei's public listing protocol. It reads the stored
// resource by ID. Send neither a user-controlled URL nor a passcode across this boundary.
async function checkXunlei(row, read, internalToken) {
  const id = Number(row.resource_link_id ?? row.id);
  if (!Number.isSafeInteger(id) || id <= 0 || !internalToken || !row.movie_id) return 'INDETERMINATE';
  const result = await read('http://backend:8880/api/internal/resource-hub/resources/' + id + '/check-xunlei', {
    method: 'POST', headers: { 'X-Internal-Token': internalToken },
  });
  const data = result?.data;
  if (result?.code !== 'OK' || data?.resourceId !== id || data.provider !== 'XUNLEI' || data.movieId !== row.movie_id
      || data.urlHash !== createHash('sha256').update(row.resource_url).digest('hex')) return 'INDETERMINATE';
  return data.status === 'AVAILABLE' || data.status === 'UNAVAILABLE' ? data.status : 'INDETERMINATE';
}

function checkBaiduResponse(body) {
  // Match BaiduWebClient.apiError. Login and verification challenges must stop this attempt.
  if ([2, -8, -10].includes(body.errno)) throw new Unavailable();
  if (body.errno !== 0) throw new Error('Baidu check inconclusive');
}

async function baiduPages(id, code, read) {
  const base = 'https://pan.baidu.com';
  if (!/^1[A-Za-z0-9_-]{1,80}$/.test(id)) throw new Error('Invalid Baidu share ID');
  const shorturl = id.slice(1);
  const headers = { referer: base + '/s/' + id, 'user-agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64)' };
  // The extraction grant is scoped to this single traversal. No account cookies are used.
  if (code) {
    if (code.length !== 4) throw new Error('Invalid Baidu extraction code');
    const verification = await read(base + '/share/verify?surl=' + shorturl + '&web=1&clienttype=0', {
      method: 'POST', headers, body: new URLSearchParams({ pwd: code, vcode: '', vcode_str: '' }),
    });
    checkBaiduResponse(verification);
    if (!/^[\w%+./=-]{1,4096}$/.test(verification.randsk || '')) {
      throw new Error('Baidu verification incomplete');
    }
    headers.cookie = 'BDCLND=' + verification.randsk;
  }
  return async (folder, page = 1) => {
    const params = new URLSearchParams({ shorturl, page, web: 1, num: 50, order: 'time', desc: 1,
      showempty: 0, clienttype: 0, root: folder ? 0 : 1 });
    if (folder) params.set('dir', folder);
    const body = await read(base + '/share/list?' + params, { headers });
    checkBaiduResponse(body);
    const entries = body.list.map(file => {
      if (restricted(file)) return null;
      const folder = String(file.isdir) === '1';
      if (!folder && String(file.isdir) !== '0') throw new Error('Missing file type');
      return { folder, id: folder ? file.path : file.fs_id, name: file.server_filename, size: file.size };
    });
    return { entries, next: entries.length === 50 || Number(body.has_more) === 1 ? page + 1 : null };
  };
}

const readers = { QUARK: quarkPages, BAIDU: baiduPages };

function hasId(entry) {
  const id = entry?.id;
  if (typeof id === 'string') return id.trim().length > 0;
  return Number.isInteger(id) && id > 0;
}

async function findVideo(list) {
  const pending = [{ folder: '', depth: 0 }];
  const folders = new Set();
  let incomplete = false;
  for (let index = 0; index < pending.length; index++) {
    if (index >= maxPages) return 'INDETERMINATE';
    const { folder, depth, page } = pending[index];
    const { entries, next } = await list(folder, page);
    for (const entry of entries) {
      if (!hasId(entry)) {
        incomplete = true;
      } else if (entry.folder) {
        if (folders.has(entry.id)) continue;
        folders.add(entry.id);
        if (depth < maxDepth) pending.push({ folder: entry.id, depth: depth + 1 });
        else incomplete = true;
      } else if (typeof entry.name !== 'string' || !entry.name) {
        incomplete = true;
      } else if (videoFile.test(entry.name)) {
        const bytes = typeof entry.size === 'string' && /^\d+$/.test(entry.size) ? Number(entry.size) : entry.size;
        if (!Number.isSafeInteger(bytes) || bytes < 0) incomplete = true;
        else if (bytes > 0) return 'AVAILABLE';
      }
    }
    if (next && next === page) incomplete = true;
    else if (next) pending.push({ folder, depth, page: next });
  }
  return incomplete ? 'INDETERMINATE' : 'UNAVAILABLE';
}

export async function verifyPublicationShare(row, {
  request = fetch, timeoutMs = row?.provider === 'XUNLEI' ? 12000 : 9000,
  internalToken = process.env.SOCIAL_PUBLISHER_TOKEN,
} = {}) {
  const match = shareUrl.exec(row?.resource_url);
  if (!match || hosts[row.provider] !== match[1]) return 'INDETERMINATE';
  const signal = AbortSignal.timeout(timeoutMs);
  async function read(url, options) {
    signal.throwIfAborted();
    const response = await request(url, { ...options, signal, redirect: 'error', cache: 'no-store' });
    if (!response.ok) {
      if (row.provider === 'QUARK' && response.status === 400) quarkResult(await response.json());
      throw new Error('Share service unavailable');
    }
    const body = await response.json();
    signal.throwIfAborted();
    return body;
  }
  try {
    const code = shareCode(row);
    if (row.provider === 'XUNLEI') return await checkXunlei(row, read, internalToken);
    const list = await readers[row.provider](match[2], code, read);
    return await findVideo(list);
  } catch (error) {
    // Errors may contain a URL, extraction code, or provider token. Expose only the outcome.
    return error instanceof Unavailable ? 'UNAVAILABLE' : 'INDETERMINATE';
  }
}
