import { publishTieba, tiebaForumsHealth, configuredForum } from './tieba.mjs';
import { confirmTiebaNotPosted, tiebaPublicationGate } from './tieba-publication.mjs';
import { preparePoster } from './poster.mjs';
import http from 'node:http';
import { dailyMarker, checkDaily, createPublishTaskRunner, ownedWeiboMarker } from './publish-task.mjs';
import { publishQqPost } from './publish-qq.mjs';
import { authenticated, validateConfiguration } from './security.mjs';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { spawn } from 'node:child_process';
import mysql from 'mysql2/promise';
import { compact, publishWeiboWeb, weiboWebHealth } from './weibo-web.mjs';
import { restoreWeiboSession, startWeiboLogin, weiboLoginStatus } from './weibo-sso-login.mjs';
import { startTiebaLogin, tiebaLoginStatus, closeTiebaLogin } from './tieba-sso-login.mjs';
import { activity, requestRoute } from './service-activity.mjs';

const port = Number(process.env.SOCIAL_PUBLISHER_PORT || 8093);
validateConfiguration(process.env);
const internalToken = process.env.SOCIAL_PUBLISHER_TOKEN;
const qqAccountsRoot = path.resolve(process.env.QQ_CHANNEL_ACCOUNTS_ROOT || '/data/qq-accounts');
const qqAccountKeyPattern = /^[A-Za-z0-9][A-Za-z0-9_-]{1,31}$/;
const qqLoginAttempts = new Map();
const qqStatusCache = new Map();
const qqDestinationCache = new Map();
const QQ_STATUS_CACHE_TTL_MS = 45_000;
const QQ_STATUS_CONCURRENCY = 2;
const QQ_DESTINATION_CACHE_TTL_MS = 5 * 60 * 1000;
const QQ_LOGIN_ATTEMPT_RETENTION_MS = 5 * 60 * 1000;
const TERMINAL_QQ_ATTEMPT_STATUSES = new Set(['AUTHORIZED', 'FAILED', 'EXPIRED']);
const MAX_CLI_OUTPUT_BYTES = 2 * 1024 * 1024;
const SIGKILL_GRACE_MS = 2_000;
const pool = mysql.createPool({
  host: process.env.DB_HOST || 'host.docker.internal',
  port: Number(process.env.DB_PORT || 3306),
  user: process.env.DB_USER,
  password: process.env.DB_PASSWORD || '',
  database: process.env.DB_NAME || 'gying',
  charset: 'utf8mb4',
  connectionLimit: 4,
});

function writeJson(res, status, payload) {
  const body = Buffer.from(JSON.stringify(payload));
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': body.length,
    'Cache-Control': 'no-store',
  });
  res.end(body);
}

function readJsonBody(req, limit = 8192) {
  return new Promise((resolve, reject) => {
    let body = '';
    req.setEncoding('utf8');
    req.on('data', chunk => {
      body += chunk;
      if (body.length > limit) {
        reject(new Error('Request body is too large'));
        req.destroy();
      }
    });
    req.on('end', () => {
      if (!body.trim()) {
        resolve({});
        return;
      }
      try {
        resolve(JSON.parse(body));
      } catch {
        reject(new Error('Request body must be valid JSON'));
      }
    });
    req.on('error', reject);
  });
}

function run(command, args, options = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, {
      env: { ...process.env, ...(options.env || {}) },
      windowsHide: true,
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    const finishActivity = activity.beginWork('cli');
    options.onChild?.(child);
    let stdout = '';
    let stderr = '';
    let stdoutBytes = 0;
    let stderrBytes = 0;
    let settled = false;
    let killTimer = null;

    const settleResolve = value => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(value);
    };

    const settleReject = error => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      reject(error);
    };

    const terminate = reason => {
      if (child.exitCode === null && child.signalCode === null) {
        try { child.kill('SIGTERM'); } catch {}
        if (!killTimer) {
          killTimer = setTimeout(() => {
            if (child.exitCode === null && child.signalCode === null) {
              try { child.kill('SIGKILL'); } catch {}
            }
          }, SIGKILL_GRACE_MS);
          killTimer.unref();
        }
      }
      settleReject(new Error(reason));
    };

    const timer = setTimeout(() => {
      terminate(`${command} timed out`);
    }, options.timeoutMs || 120000);

    child.stdout.on('data', chunk => {
      if (settled) return;
      stdoutBytes += chunk.length;
      if (stdoutBytes > MAX_CLI_OUTPUT_BYTES) {
        terminate(`${command} stdout exceeded ${MAX_CLI_OUTPUT_BYTES} bytes`);
        return;
      }
      stdout += chunk.toString();
    });

    child.stderr.on('data', chunk => {
      if (settled) return;
      stderrBytes += chunk.length;
      if (stderrBytes > MAX_CLI_OUTPUT_BYTES) {
        terminate(`${command} stderr exceeded ${MAX_CLI_OUTPUT_BYTES} bytes`);
        return;
      }
      stderr += chunk.toString();
    });

    child.on('error', error => {
      clearTimeout(timer);
      if (killTimer) {
        clearTimeout(killTimer);
        killTimer = null;
      }
      settleReject(error);
    });

    child.on('close', code => {
      finishActivity(0, code === 0 ? 'complete' : 'error');
      clearTimeout(timer);
      if (killTimer) {
        clearTimeout(killTimer);
        killTimer = null;
      }
      if (settled) return;
      if (code !== 0) {
        settleReject(new Error(`${command} exited ${code}: ${compact(stderr || stdout, 1000)}`));
        return;
      }
      settleResolve(stdout.trim());
    });
  });
}

function validateQqAccountKey(value) {
  const key = String(value || '').trim();
  if (!qqAccountKeyPattern.test(key)) {
    throw new Error('QQ account key must be 2-32 characters using letters, numbers, _ or -');
  }
  return key;
}

function qqAccountHome(accountKey) {
  const key = validateQqAccountKey(accountKey);
  return path.join(qqAccountsRoot, key);
}

function qqEnvironment(accountKey) {
  return {
    QQ_AI_CONNECT_TOKEN: '',
    HOME: qqAccountHome(accountKey),
  };
}

function qqStatusReady(result) {
  const data = result?.data || result || {};
  return Boolean(result?.success && (data.valid === true || data.status === 'authorized'));
}

function qqAttemptView(attempt) {
  return {
    accountKey: attempt.accountKey,
    status: attempt.status,
    verificationUri: attempt.verificationUri || null,
    expiresInSeconds: attempt.expiresInSeconds || null,
    expiresAt: attempt.expiresAt || null,
    error: attempt.error || null,
  };
}

async function mapWithConcurrency(items, limit, worker) {
  const results = new Array(items.length);
  let nextIndex = 0;
  const workerCount = Math.min(limit, items.length);
  await Promise.all(Array.from({ length: workerCount }, async () => {
    while (nextIndex < items.length) {
      const index = nextIndex++;
      results[index] = await worker(items[index], index);
    }
  }));
  return results;
}

function evictFinishedQqLoginAttempts(now = Date.now()) {
  for (const [key, attempt] of qqLoginAttempts.entries()) {
    if (
      TERMINAL_QQ_ATTEMPT_STATUSES.has(attempt.status)
      && attempt.finishedAt !== null
      && now - attempt.finishedAt >= QQ_LOGIN_ATTEMPT_RETENTION_MS
    ) {
      if (attempt.cleanupTimer) clearTimeout(attempt.cleanupTimer);
      qqLoginAttempts.delete(key);
    }
  }
}

async function readQqStatus(accountKey, { bypassCache = false } = {}) {
  if (!bypassCache) {
    const cached = qqStatusCache.get(accountKey);
    if (cached && cached.expiresAt > Date.now()) {
      return cached.value;
    }
  }
  const result = parseJsonOutput(await run(
    'tencent-channel-cli',
    ['login', 'status', '--json'],
    { env: qqEnvironment(accountKey), timeoutMs: 30000 },
  ));
  const data = result.data || {};
  const ready = qqStatusReady(result);
  const status = {
    accountKey,
    status: ready ? 'AUTHORIZED' : 'UNAUTHORIZED',
    ready,
    valid: Boolean(data.valid),
    message: data.message || null,
    tokenSource: data.tokenSource || null,
  };
  qqStatusCache.set(accountKey, { value: status, expiresAt: Date.now() + QQ_STATUS_CACHE_TTL_MS });
  return status;
}

async function qqAccountKeys() {
  evictFinishedQqLoginAttempts();
  await fs.mkdir(qqAccountsRoot, { recursive: true });
  const entries = await fs.readdir(qqAccountsRoot, { withFileTypes: true });
  const keys = entries.filter(entry => entry.isDirectory() && qqAccountKeyPattern.test(entry.name)).map(entry => entry.name);
  for (const key of qqLoginAttempts.keys()) if (!keys.includes(key)) keys.push(key);
  return keys.sort();
}

async function qqAccountList() {
  const keys = await qqAccountKeys();
  return mapWithConcurrency(keys, QQ_STATUS_CONCURRENCY, async accountKey => {
    const attempt = qqLoginAttempts.get(accountKey);
    if (attempt && ['WAITING', 'AUTHORIZED', 'FAILED', 'EXPIRED'].includes(attempt.status)) {
      return { accountKey, status: attempt.status, ready: attempt.status === 'AUTHORIZED', error: attempt.error || null };
    }
    try {
      return await readQqStatus(accountKey);
    } catch (error) {
      return { accountKey, status: 'UNAUTHORIZED', ready: false, error: compact(error.message, 1000) };
    }
  });
}

async function startQqLogin(accountKeyValue, force = false) {
  evictFinishedQqLoginAttempts();
  const accountKey = validateQqAccountKey(accountKeyValue);
  const current = qqLoginAttempts.get(accountKey);
  if (current?.status === 'WAITING') return qqAttemptView(current);
  if (current?.cleanupTimer) clearTimeout(current.cleanupTimer);
  if (!force) {
    try {
      if ((await readQqStatus(accountKey, { bypassCache: true })).ready) {
        throw new Error(`QQ account ${accountKey} is already authorized`);
      }
    } catch (error) {
      if (String(error.message).includes('already authorized')) throw error;
    }
  }
  const home = qqAccountHome(accountKey);
  await fs.mkdir(home, { recursive: true });
  const qrPath = path.join(os.tmpdir(), `gying-qq-${accountKey}-${Date.now()}.png`);
  const login = parseJsonOutput(await run(
    'tencent-channel-cli',
    ['login', '--json', '--qrcode-path', qrPath, ...(force ? ['--yes'] : [])],
    { env: qqEnvironment(accountKey), timeoutMs: 30000 },
  ));
  const data = login.data || login;
  await fs.rm(qrPath, { force: true });
  const expiresInSeconds = Number(data.expires_in_s || 600);
  const attempt = {
    accountKey,
    status: 'WAITING',
    verificationUri: data.verification_uri || null,
    expiresInSeconds,
    expiresAt: new Date(Date.now() + expiresInSeconds * 1000).toISOString(),
    error: null,
    child: null,
    finishedAt: null,
    cleanupTimer: null,
  };
  qqLoginAttempts.set(accountKey, attempt);
  const finishActivity = activity.beginWork('qq-login');
  void run(
    'tencent-channel-cli',
    ['login', 'poll-token', '--json'],
    {
      env: qqEnvironment(accountKey),
      timeoutMs: Math.max(expiresInSeconds + 60, 120) * 1000,
      onChild: child => { attempt.child = child; },
    },
  ).then(output => {
    const result = parseJsonOutput(output);
    attempt.status = qqStatusReady(result) ? 'AUTHORIZED' : 'FAILED';
    attempt.error = attempt.status === 'FAILED' ? compact(result.data?.message || result.message || 'QQ authorization failed', 1000) : null;
  }).catch(error => {
    attempt.status = attempt.status === 'WAITING' ? 'EXPIRED' : 'FAILED';
    attempt.error = compact(error.message, 1000);
  }).finally(() => {
    finishActivity(0, attempt.status === 'AUTHORIZED' ? 'complete' : 'error');
    attempt.child = null;
    attempt.finishedAt = Date.now();
    qqStatusCache.delete(accountKey);
    attempt.cleanupTimer = setTimeout(() => {
      if (qqLoginAttempts.get(accountKey) === attempt) {
        qqLoginAttempts.delete(accountKey);
      }
    }, QQ_LOGIN_ATTEMPT_RETENTION_MS);
    attempt.cleanupTimer.unref();
  });
  return qqAttemptView(attempt);
}

async function qqLoginStatus(accountKeyValue) {
  evictFinishedQqLoginAttempts();
  const accountKey = validateQqAccountKey(accountKeyValue);
  const attempt = qqLoginAttempts.get(accountKey);
  if (attempt) return qqAttemptView(attempt);
  return readQqStatus(accountKey);
}

async function removeQqAccount(accountKeyValue) {
  const accountKey = validateQqAccountKey(accountKeyValue);
  const attempt = qqLoginAttempts.get(accountKey);
  if (attempt?.cleanupTimer) clearTimeout(attempt.cleanupTimer);
  if (attempt?.child) attempt.child.kill();
  qqLoginAttempts.delete(accountKey);
  qqStatusCache.delete(accountKey);
  for (const key of qqDestinationCache.keys()) {
    if (key.startsWith(`${accountKey}\0`)) qqDestinationCache.delete(key);
  }
  await fs.rm(qqAccountHome(accountKey), { recursive: true, force: true });
  return { accountKey, deleted: true };
}

function parseJsonOutput(output) {
  const text = String(output || '').trim();
  try {
    return JSON.parse(text);
  } catch {
    const lines = text.split(/\r?\n/).reverse();
    for (const line of lines) {
      try {
        return JSON.parse(line);
      } catch {
        // Continue until a JSON line is found.
      }
    }
  }
  throw new Error(`Command returned non-JSON output: ${compact(text, 1000)}`);
}

function truncate(value, limit) {
  const chars = Array.from(String(value || '').trim());
  return chars.length > limit ? `${chars.slice(0, limit - 1).join('')}…` : chars.join('');
}

function render(template, row) {
  const type = ['tv', 'series', 'show', 'drama'].includes(String(row.media_type || '').toLowerCase())
    ? '剧集'
    : '电影';
  const link = row.platform === 'QQ_CHANNEL'
    ? `[查看资源](${row.resource_url})`
    : row.resource_url;
  const summary = String(row.summary || '').trim() || '暂无简介';
  const intro = row.platform === 'WEIBO' ? summary : truncate(summary, 600);
  return String(template || '{{title}}\n{{link}}')
    .replaceAll('{{title}}', row.title || row.movie_id)
    .replaceAll('{{year}}', row.release_year || '')
    .replaceAll('{{type}}', type)
    .replaceAll('{{link}}', link)
    .replaceAll('{{intro}}', intro);
}

async function loadPost(logId) {
  const [rows] = await pool.query(
    `SELECT l.id, l.target_id, l.platform, l.resource_link_id, l.movie_id,
            t.platform AS target_platform, t.enabled, t.auto_post_enabled, t.account_key, t.name AS target_name, t.target_ref, t.channel_ref, t.template,
            rl.url AS resource_url, rl.source AS resource_source, l.error_message,
            (rl.source IN ('GYING_PUBLISHED', 'RESOURCE_HUB') AND rl.movie_id = l.movie_id
              AND rl.status = 'ACTIVE' AND rl.deleted_at IS NULL AND rl.link_status = 'NORMAL'
              AND rl.audit_status = 1 AND rl.auto_collected = 1 AND rl.type = 'DISK'
              AND (rl.source = 'RESOURCE_HUB' OR TRIM(COALESCE(rl.source_ref, '')) <> '') AND rl.validated_at IS NOT NULL
              AND COALESCE(rl.last_check_error, '') = '' AND COALESCE(rl.report_count, 0) = 0
              AND REGEXP_LIKE(rl.url, CONCAT('^https://', CASE rl.provider
                WHEN 'QUARK' THEN 'pan[.]quark[.]cn' WHEN 'BAIDU' THEN 'pan[.]baidu[.]com'
                WHEN 'XUNLEI' THEN 'pan[.]xunlei[.]com' END, '/s/[a-zA-Z0-9_-]+([?][^[:space:]#]*)?$'), 'c')
              AND m.deleted_at IS NULL AND COALESCE(m.status, 'ACTIVE') = 'ACTIVE'
              AND NOT EXISTS (SELECT 1 FROM social_post_log other WHERE other.target_id = l.target_id
                              AND other.movie_id = l.movie_id AND other.id <> l.id)) AS owned_eligible,
            COALESCE(NULLIF(m.title_cn, ''), NULLIF(m.title_en, ''), m.id) AS title,
            COALESCE(m.year, '') AS release_year,
            LOWER(COALESCE(NULLIF(m.tmdb_type, ''), NULLIF(m.category, ''), 'movie')) AS media_type,
            COALESCE(m.summary, '') AS summary,
            COALESCE(m.poster_url, '') AS poster_url
       FROM social_post_log l
       JOIN social_publish_target t ON t.id = l.target_id
       JOIN resource_link rl ON rl.id = l.resource_link_id
       JOIN movie_metadata m ON m.id = l.movie_id
      WHERE l.id = ?
      LIMIT 1`,
    [logId],
  );
  if (!rows.length) throw new Error('Social post log not found');
  return rows[0];
}

function qqDestinationCacheKey(row) {
  return `${row.account_key}\0${row.target_ref || ''}\0${row.channel_ref || ''}`;
}

async function resolveQqDestination(row) {
  const cacheKey = qqDestinationCacheKey(row);
  const cached = qqDestinationCache.get(cacheKey);
  if (cached && cached.expiresAt > Date.now()) {
    return cached.value;
  }
  if (cached) qqDestinationCache.delete(cacheKey);
  const env = qqEnvironment(row.account_key);
  const joined = parseJsonOutput(await run(
    'tencent-channel-cli',
    ['manage', 'get-my-join-guild-info', '--json'],
    { env },
  ));
  const guilds = [
    ...(joined.data?.created_guilds || []),
    ...(joined.data?.managed_guilds || []),
    ...(joined.data?.joined_guilds || []),
  ];
  const guild = guilds.find(item =>
    String(item.guild_number || '').toLowerCase() === String(row.target_ref || '').toLowerCase()
    || String(item.guild_id || '') === String(row.target_ref || ''));
  if (!guild) throw new Error(`QQ account has not joined target channel ${row.target_ref}`);
  if (row.channel_ref) {
    const destination = { guildId: guild.guild_id, channelId: row.channel_ref };
    qqDestinationCache.set(cacheKey, { value: destination, expiresAt: Date.now() + QQ_DESTINATION_CACHE_TTL_MS });
    return destination;
  }
  const channels = parseJsonOutput(await run(
    'tencent-channel-cli',
    ['manage', 'get-guild-channel-list', '--guild-id', String(guild.guild_id), '--json'],
    { env },
  )).data?.channels || [];
  const channel = channels.find(item => ['全部', '帖子广场'].includes(item.channel_name));
  if (!channel) throw new Error(`No post board found in QQ channel ${row.target_ref}`);
  const destination = { guildId: guild.guild_id, channelId: channel.channel_id };
  qqDestinationCache.set(cacheKey, { value: destination, expiresAt: Date.now() + QQ_DESTINATION_CACHE_TTL_MS });
  return destination;
}

function reportCleanupError(error) {
  console.error('security_event=publish_cleanup_failed', error?.constructor?.name || 'Error');
}

const publish = createPublishTaskRunner({
  db: pool,
  onPersistenceError(error) {
    console.error('security_event=publish_state_write_failed', error?.constructor?.name || 'Error');
  },
  async work(logId, beforeSend, confirmedForum, confirmedOwnedWeibo, dailySync, review) {
    const row = await loadPost(logId);
    if (review) {
      if (row.platform !== 'TIEBA' || row.owned_eligible !== 1 || row.movie_id !== review.movieId
          || Number(row.resource_link_id) !== review.resourceId || Number(row.target_id) !== review.targetId) {
        throw new Error('Tieba reviewed share is no longer eligible');
      }
      dailySync = String(row.error_message || '').startsWith(dailyMarker);
    }
    checkDaily(row, dailySync, confirmedOwnedWeibo);
    if (!dailySync && row.platform === 'WEIBO') {
      const manual = String(row.error_message || '').startsWith(ownedWeiboMarker);
      if (manual || row.resource_source === 'GYING_PUBLISHED' || confirmedOwnedWeibo) {
        if (!manual || !confirmedOwnedWeibo || !row.enabled || row.owned_eligible !== 1 || row.resource_source !== 'GYING_PUBLISHED') {
          throw new Error('Weibo owned resource is ineligible or lacks manual confirmation');
        }
      }
    }
    const content = render(row.template, row);
    let posterPath = null;
    try {
      let published;
      if (row.target_platform !== row.platform) throw new Error('Publishing platform mismatch');
      const prepareMedia = async () => {
        posterPath = await preparePoster(row.poster_url);
        if (row.poster_url && !posterPath) throw new Error('Poster preparation failed');
        return posterPath;
      };
      if (['QQ_CHANNEL', 'WEIBO'].includes(row.platform)) await prepareMedia();
      if (row.platform === 'QQ_CHANNEL') {
        try {
          published = await publishQqPost(row, content, posterPath, {
            beforeSend, resolveDestination: resolveQqDestination, run,
            environment: qqEnvironment, parseOutput: parseJsonOutput, onCleanupError: reportCleanupError,
          });
        } catch (error) {
          qqDestinationCache.delete(qqDestinationCacheKey(row));
          throw error;
        }
      } else if (row.platform === 'WEIBO') {
        published = await publishWeiboWeb(content, { posterPath, beforeSend });
      } else if (row.platform === 'TIEBA') {
        if (row.resource_source === 'GYING_PUBLISHED' && row.owned_eligible !== 1) {
          throw new Error('Tieba owned share no longer eligible');
        }
        published = await publishTieba(row, content, { confirmedForum, beforeSend, prepareMedia,
          checkInterval: () => tiebaPublicationGate(pool, logId),
        });
      } else {
        throw new Error(`Unsupported social platform ${row.platform}`);
      }
      return { ...published, platform: row.platform };
    } finally {
      if (posterPath) {
        try { await fs.rm(posterPath, { force: true }); } catch (error) { reportCleanupError(error); }
      }
    }
  },
});

let forumCheck;
function forumHealth() {
  if (!forumCheck || Date.now() >= forumCheck.expires) {
    const check = { expires: Date.now() + 60000 };
    check.result = tiebaForumsHealth().then(state => {
      check.expires = Date.now() + (state.ready && state.forums.every(f => f.ready) ? 60000 : 10000);
      return state;
    });
    forumCheck = check;
  }
  return forumCheck.result;
}

async function health() {
  const result = { ok: true, qq: {}, weibo: {} };
  try {
    const accounts = await qqAccountList();
    result.qq.accounts = accounts;
    result.qq.configured = accounts.length > 0;
    result.qq.ready = accounts.some(account => account.ready);
  } catch (error) {
    result.qq.configured = false;
    result.qq.ready = false;
    result.qq.error = compact(error.message, 1000);
  }
  result.weibo = weiboWebHealth();
  result.tieba = { ...await forumHealth(), loginStatus: tiebaLoginStatus().status };
  if (result.tieba.configured) {
    result.tieba.publication = await tiebaPublicationGate(pool).catch(() => ({ status: 'ERROR' }));
  }
  return result;
}

const server = http.createServer(async (req, res) => {
  const authorized = authenticated(internalToken, req.headers['x-internal-token']);
  let finishActivity;
  try {
    const url = new URL(req.url || '/', 'http://social-publisher');
    if (activity.enabled) finishActivity = activity.observeRequest(req, res, requestRoute(req.method, url, authorized));
    if (req.method === 'GET' && url.pathname === '/health') {
      writeJson(res, 200, authorized ? await health() : { ok: true });
      return;
    }
    if (!authorized) {
      writeJson(res, 401, { error: 'Unauthorized' });
      return;
    }
    if (req.method === 'GET' && url.pathname === '/accounts/qq') {
      writeJson(res, 200, { accounts: await qqAccountList() });
      return;
    }
    if (req.method === 'POST' && url.pathname === '/accounts/qq/login') {
      const body = await readJsonBody(req);
      writeJson(res, 200, await startQqLogin(body.accountKey, Boolean(body.force)));
      return;
    }
    const qqLoginMatch = url.pathname.match(/^\/accounts\/qq\/([^/]+)\/login-status$/);
    if (req.method === 'GET' && qqLoginMatch) {
      writeJson(res, 200, await qqLoginStatus(decodeURIComponent(qqLoginMatch[1])));
      return;
    }
    const qqAccountMatch = url.pathname.match(/^\/accounts\/qq\/([^/]+)$/);
    if (req.method === 'DELETE' && qqAccountMatch) {
      writeJson(res, 200, await removeQqAccount(decodeURIComponent(qqAccountMatch[1])));
      return;
    }
    if (req.method === 'POST' && url.pathname === '/accounts/weibo/login') {
      const body = await readJsonBody(req);
      writeJson(res, 200, await startWeiboLogin(Boolean(body.force)));
      return;
    }
    if (req.method === 'GET' && url.pathname === '/accounts/weibo/login-status') {
      writeJson(res, 200, weiboLoginStatus());
      return;
    }
    if (req.method === 'GET' && url.pathname === '/accounts/weibo/session-status') {
      writeJson(res, 200, weiboWebHealth());
      return;
    }
    if (req.method === 'POST' && url.pathname === '/accounts/tieba/login') {
      await readJsonBody(req);
      if (shuttingDown) return writeJson(res, 503, { error: 'Shutting down' });
      forumCheck = null;
      writeJson(res, 200, startTiebaLogin());
      return;
    }
    if (req.method === 'GET' && url.pathname === '/accounts/tieba/login-status') {
      writeJson(res, 200, tiebaLoginStatus());
      return;
    }
    const reviewMatch = url.pathname.match(/^\/posts\/(\d+)\/confirm-tieba-not-posted$/);
    if (req.method === 'POST' && reviewMatch) {
      const logId = Number(reviewMatch[1]);
      const body = await readJsonBody(req);
      const closed = await confirmTiebaNotPosted(pool, logId, body, configuredForum(body?.confirmedForum));
      writeJson(res, closed ? 200 : 409, closed
        ? { ok: true, logId, status: 'FAILED', retryable: false }
        : { ok: false, error: 'Review the forum, log and attempt before closing' });
      return;
    }
    const reviewedPost = url.pathname.match(/^\/posts\/(\d+)\/reviewed-tieba$/);
    if (req.method === 'POST' && reviewedPost) {
      const body = await readJsonBody(req);
      if (!body || body.confirmedNotPosted !== true) {
        writeJson(res, 400, { ok: false, error: 'Review required' });
        return;
      }
      const result = await publish(Number(reviewedPost[1]), body.confirmedForum, false, false, body);
      writeJson(res, result.status === 'REVIEW_REQUIRED' ? 409 : 200, result);
      return;
    }
    const postMatch = url.pathname.match(/^\/posts\/(\d+)$/);
    if (req.method === 'POST' && postMatch) {
      const body = await readJsonBody(req);
      writeJson(res, 200, await publish(Number(postMatch[1]), body?.confirmedForum, body?.confirmedOwnedWeibo === true, body?.dailySync === true));
      return;
    }
    writeJson(res, 404, { error: 'Not found' });
  } catch (error) {
    if (activity.enabled && !finishActivity) finishActivity = activity.observeRequest(req, res, 'other');
    console.error('security_event=upstream_error', error?.constructor?.name || 'Error');
    writeJson(res, 502, { error: 'Upstream request failed' });
  } finally {
    finishActivity?.();
  }
});

server.on('connection', socket => activity.observeConnection(socket));
server.requestTimeout = 15_000;
server.headersTimeout = 10_000;
server.maxHeadersCount = 64;
server.listen(port, '0.0.0.0', () => {
  activity.start();
  void restoreWeiboSession();
  console.log(`social publisher listening on ${port}`);
});

let shuttingDown = false;
async function shutdown(signal) {
  if (shuttingDown) return;
  shuttingDown = true;
  console.log(`social publisher received ${signal}, shutting down`);
  for (const attempt of qqLoginAttempts.values()) {
    if (attempt.cleanupTimer) clearTimeout(attempt.cleanupTimer);
    if (attempt.child) {
      try { attempt.child.kill('SIGTERM'); } catch {}
    }
  }
  const forceExit = setTimeout(() => process.exit(1), 10_000);
  forceExit.unref();
  try {
    await Promise.all([closeTiebaLogin(), new Promise(resolve => {
      server.close(resolve);
      server.closeIdleConnections?.();
    })]);
    await pool.end();
    activity.stop();
    clearTimeout(forceExit);
    process.exit(0);
  } catch (error) {
    activity.stop();
    console.error('social publisher shutdown error', error?.constructor?.name || 'Error');
    clearTimeout(forceExit);
    process.exit(1);
  }
}

process.once('SIGTERM', () => { void shutdown('SIGTERM'); });
process.once('SIGINT', () => { void shutdown('SIGINT'); });
