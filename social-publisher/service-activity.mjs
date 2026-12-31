import { randomUUID } from 'node:crypto';

const requestRoutes = new Set(['health', 'health-detail', 'qq-accounts', 'qq-login', 'qq-login-status',
  'qq-remove', 'weibo-login', 'weibo-login-status', 'weibo-session-status', 'tieba-login', 'tieba-login-status', 'tieba-review', 'publish', 'other']);
const workKinds = new Set(['cli', 'qq-login', 'weibo-login', 'tieba-login', 'browser', 'session-restore']);
const noop = () => {};

export function requestRoute(method, rawUrl, detailedHealth = false) {
  let pathname;
  try { pathname = (rawUrl instanceof URL ? rawUrl : new URL(rawUrl || '/', 'http://social-publisher')).pathname; } catch { return 'other'; }
  if (method === 'GET' && pathname === '/health') return detailedHealth ? 'health-detail' : 'health';
  if (method === 'GET' && pathname === '/accounts/qq') return 'qq-accounts';
  if (method === 'POST' && pathname === '/accounts/qq/login') return 'qq-login';
  if (method === 'GET' && /^\/accounts\/qq\/[^/]+\/login-status$/.test(pathname)) return 'qq-login-status';
  if (method === 'DELETE' && /^\/accounts\/qq\/[^/]+$/.test(pathname)) return 'qq-remove';
  if (method === 'POST' && pathname === '/accounts/weibo/login') return 'weibo-login';
  if (method === 'GET' && pathname === '/accounts/weibo/login-status') return 'weibo-login-status';
  if (method === 'GET' && pathname === '/accounts/weibo/session-status') return 'weibo-session-status';
  if (method === 'POST' && pathname === '/accounts/tieba/login') return 'tieba-login';
  if (method === 'GET' && pathname === '/accounts/tieba/login-status') return 'tieba-login-status';
  if (method === 'POST' && /^\/posts\/\d+\/confirm-tieba-not-posted$/.test(pathname)) return 'tieba-review';
  if (method === 'POST' && /^\/posts\/\d+(?:\/reviewed-tieba)?$/.test(pathname)) return 'publish';
  return 'other';
}

export function createActivityMonitor({ enabled = false, emit = () => true,
  clock = () => process.hrtime.bigint(), wall = () => Date.now() } = {}) {
  const generation = randomUUID();
  const started = clock();
  let updated = started;
  let lastEmit = started;
  let busyNs = 0n;
  let connectionBusyNs = 0n;
  let active = 0;
  let peakActive = 0;
  let connections = 0;
  let peakConnections = 0;
  let emitFailures = 0;
  let timer;
  const requests = Object.create(null);
  const work = Object.create(null);

  function advance(now) {
    const elapsed = now > updated ? now - updated : 0n;
    if (active) busyNs += elapsed;
    if (connections) connectionBusyNs += elapsed;
    updated = now;
  }

  function begin(rows, key, business) {
    if (!enabled) return noop;
    const since = clock();
    advance(since);
    const row = rows[key] ||= { started: 0, finished: 0, active: 0, peak: 0, complete: 0,
      aborted: 0, error: 0, '2xx': 0, '3xx': 0, '4xx': 0, '5xx': 0, other: 0,
      durationNs: 0n, maxDurationNs: 0n };
    row.started++;
    row.active++;
    row.peak = Math.max(row.peak, row.active);
    if (business) peakActive = Math.max(peakActive, ++active);
    let ended = false;
    return (status = 0, outcome = 'complete') => {
      if (ended) return;
      ended = true;
      const now = clock();
      advance(now);
      const elapsed = now > since ? now - since : 0n;
      row.active--;
      row.finished++;
      row[['complete', 'aborted', 'error'].includes(outcome) ? outcome : 'error']++;
      row[Number.isInteger(status) && status >= 200 && status < 600 ? `${Math.floor(status / 100)}xx` : 'other']++;
      row.durationNs += elapsed;
      if (elapsed > row.maxDurationNs) row.maxDurationNs = elapsed;
      if (business) active--;
    };
  }

  function serializeRows(rows) {
    return Object.fromEntries(Object.entries(rows).map(([key, row]) => [key,
      { ...row, durationNs: String(row.durationNs), maxDurationNs: String(row.maxDurationNs) }]));
  }

  function snapshot(phase = 'sample') {
    const now = clock();
    advance(now);
    return { event: 'service_activity', schema: 1, service: 'publisher', generation,
      phase: ['start', 'sample', 'stop'].includes(phase) ? phase : 'sample', epochMs: wall(),
      uptimeNs: String(now > started ? now - started : 0n), busyNs: String(busyNs),
      connectionBusyNs: String(connectionBusyNs), active, peakActive, connections, peakConnections,
      emitFailures, requests: serializeRows(requests), work: serializeRows(work) };
  }

  function flush(phase = 'sample') {
    if (!enabled) return;
    const now = clock();
    if (phase === 'sample' && now - lastEmit < 60_000_000_000n) return;
    lastEmit = now;
    try { if (emit(snapshot(phase)) === false) emitFailures++; } catch { emitFailures++; }
  }

  return {
    enabled, snapshot, flush,
    beginWork(kind) { return begin(work, workKinds.has(kind) ? kind : 'other', true); },
    observeRequest(req, res, route) {
      if (!enabled) return noop;
      const method = ['GET', 'POST', 'DELETE'].includes(req.method) ? req.method : 'OTHER';
      const label = requestRoutes.has(route) ? route : 'other';
      const finish = begin(requests, `${method}:${label}`, label !== 'health');
      let handlerDone = false;
      let responseDone = false;
      let outcome = 'complete';
      const settle = () => { if (handlerDone && responseDone) finish(res.statusCode, outcome); };
      res.once('finish', () => { responseDone = true; settle(); });
      res.once('close', () => {
        if (!res.writableFinished) outcome = 'aborted';
        responseDone = true;
        settle();
      });
      return () => { handlerDone = true; settle(); };
    },
    observeConnection(socket) {
      if (!enabled) return;
      advance(clock());
      peakConnections = Math.max(peakConnections, ++connections);
      socket.once('close', () => { advance(clock()); connections--; });
    },
    start() {
      if (!enabled || timer) return;
      flush('start');
      timer = setInterval(() => flush(), 60_000);
      timer.unref();
    },
    stop() { clearInterval(timer); timer = undefined; flush('stop'); },
  };
}

export const activity = createActivityMonitor({
  enabled: String(process.env.SOCIAL_ACTIVITY_ENABLED || 'false').toLowerCase() === 'true',
  emit(row) {
    if (process.stdout.writableLength > 16 * 1024) return false;
    process.stdout.write(`${JSON.stringify(row)}\n`);
    return true;
  },
});
