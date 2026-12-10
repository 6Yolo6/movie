import http from 'node:http';
import fs from 'node:fs';
import { spawn, execFileSync } from 'node:child_process';
import { once } from 'node:events';
import { createHash } from 'node:crypto';
import { setTimeout as delay } from 'node:timers/promises';

const count = Number(process.env.ACTIVITY_PROFILE_COUNT || 2000);
const port = 18093;
const token = 'fixture-only-performance-token-xxxxxxxx';
const logPath = '/tmp/publisher-service.log';
const diagnostic = process.env.ACTIVITY_CPU_DIAGNOSTIC === 'true';
const clockTicks = Number(execFileSync('getconf', ['CLK_TCK'], { encoding: 'utf8' }).trim());
if (!Number.isInteger(clockTicks) || clockTicks <= 0) throw new Error('Invalid process CPU clock resolution');

function cpuSeconds(pid) {
  const fields = fs.readFileSync(`/proc/${pid}/stat`, 'utf8').split(')').slice(1).join(')').trim().split(/\s+/);
  return (Number(fields[11]) + Number(fields[12])) / clockTicks;
}

function memory(pid) {
  const text = fs.readFileSync(`/proc/${pid}/status`, 'utf8');
  return Object.fromEntries(['VmRSS', 'VmHWM'].map(name => [name, Number(text.match(new RegExp(`^${name}:\\s+(\\d+)`, 'm'))[1]) * 1024]));
}

function request(path, authorized) {
  const started = performance.now();
  return new Promise((resolve, reject) => {
    const headers = { Connection: 'close' };
    if (authorized) headers['X-Internal-Token'] = token;
    const req = http.get({ host: '127.0.0.1', port, path, agent: false, headers }, response => {
      const chunks = [];
      let size = 0;
      response.on('data', chunk => {
        size += chunk.length;
        if (size > 64 * 1024) req.destroy(new Error('Bounded fixture response exceeded the budget'));
        else chunks.push(chunk);
      });
      response.on('error', reject);
      response.on('end', () => {
        const reply = { status: response.statusCode, version: response.httpVersion,
          contentType: response.headers['content-type'], body: Buffer.concat(chunks).toString('utf8') };
        resolve({ latency: performance.now() - started, reply,
          digest: createHash('sha256').update(JSON.stringify(reply)).digest('hex') });
      });
    });
    req.setTimeout(5000, () => req.destroy(new Error('Fixture request timed out')));
    req.on('error', reject);
  });
}

const rows = [];
const log = fs.openSync(logPath, 'w');
const childArguments = diagnostic
  ? ['--cpu-prof', '--cpu-prof-dir=/tmp', '--cpu-prof-name=publisher-service.cpuprofile', '/app/index.mjs']
  : ['/app/index.mjs'];
const child = spawn(process.execPath, childArguments, {
  env: { ...process.env, SOCIAL_PUBLISHER_PORT: String(port), SOCIAL_PUBLISHER_TOKEN: token,
    DB_HOST: '127.0.0.1', DB_USER: 'fixture-user', DB_PASSWORD: 'fixture-only-unused', DB_NAME: 'fixture',
    QQ_CHANNEL_ACCOUNTS_ROOT: '/tmp/fixture-qq', WEIBO_PROFILE_ROOT: '/tmp/fixture-weibo' },
  stdio: ['ignore', log, log],
});
const closed = once(child, 'close');
let exitCode;
try {
  const deadline = Date.now() + 20000;
  while (true) {
    try {
      if ((await request('/health', false)).reply.status !== 200) throw new Error('Fixture readiness differs');
      break;
    } catch (error) {
      if (child.exitCode !== null || Date.now() >= deadline) throw error;
      await delay(50);
    }
  }
  const cases = process.env.ACTIVITY_PROFILE_CASES === 'health'
    ? [['health', '/health', false, 200]]
    : [['health', '/health', false, 200], ['denied', '/accounts/weibo/session-status', false, 401],
       ['read', '/accounts/weibo/session-status', true, 200], ['missing', '/fixture-missing', true, 404]];
  for (const [name, path, authorized, expected] of cases) {
    for (let index = 0; index < 200; index++) await request(path, authorized);
    const beforeCpu = cpuSeconds(child.pid);
    const started = performance.now();
    const samples = new Array(count);
    let next = 0;
    await Promise.all(Array.from({ length: 4 }, async () => {
      while (next < count) { const index = next++; samples[index] = await request(path, authorized); }
    }));
    const elapsedMillis = performance.now() - started;
    const usedCpu = cpuSeconds(child.pid) - beforeCpu;
    const digests = [...new Set(samples.map(sample => sample.digest))];
    if (digests.length !== 1 || samples.some(sample => sample.reply.status !== expected)) throw new Error('Fixture responses differ within the work unit');
    const latency = samples.map(sample => sample.latency);
    rows.push({ case: name, count, cpuSeconds: usedCpu, elapsedMillis,
      p95Millis: [...latency].sort((first, second) => first - second)[Math.floor(count * .95) - 1],
      latencyMillis: latency, digest: digests[0], memory: memory(child.pid) });
  }
} finally {
  if (child.exitCode === null) child.kill('SIGTERM');
  let timeout;
  try {
    [exitCode] = await Promise.race([closed, new Promise((resolve, reject) => {
      timeout = setTimeout(() => { child.kill('SIGKILL'); reject(new Error('Fixture process did not stop')); }, 15000);
    })]);
  } finally { clearTimeout(timeout); fs.closeSync(log); }
}
const summaries = fs.readFileSync(logPath, 'utf8').split('\n').filter(line => line.startsWith('{"event":"service_activity"')).map(line => JSON.parse(line));
const enabled = process.env.SOCIAL_ACTIVITY_ENABLED === 'true';
if (exitCode || (enabled && (!summaries.length || summaries.at(-1).phase !== 'stop' || summaries.at(-1).active))) throw new Error('Publisher activity shutdown summary is incomplete');
let cpuProfile;
if (diagnostic) {
  const profilePath = '/tmp/publisher-service.cpuprofile';
  if (fs.statSync(profilePath).size > 8 * 1024 ** 2) throw new Error('CPU profile exceeds the frozen evidence budget');
  cpuProfile = JSON.parse(fs.readFileSync(profilePath, 'utf8'));
}
console.log(JSON.stringify({ role: 'publisher', enabled, diagnostic, countPerCase: count, rows, exit: exitCode,
  summaries, logBytes: fs.statSync(logPath).size, cpuProfile }));
