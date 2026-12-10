import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { createActivityMonitor, requestRoute } from './service-activity.mjs';

function fixture() {
  let now = 0n;
  const records = [];
  const activity = createActivityMonitor({ enabled: true, clock: () => now, wall: () => 1,
    emit: row => records.push(row) });
  return { activity, records, time: value => { now = BigInt(value); } };
}

function response() {
  const res = new EventEmitter();
  res.statusCode = 200;
  res.writableFinished = false;
  return res;
}

test('overlapping work uses a union and completion is idempotent', () => {
  const { activity, time } = fixture();
  const first = activity.beginWork('cli');
  time(10);
  const second = activity.beginWork('qq-login');
  time(20);
  first(); first();
  time(30);
  second();
  time(50);
  const snapshot = activity.snapshot();
  assert.equal(snapshot.busyNs, '30');
  assert.equal(snapshot.active, 0);
  assert.equal(snapshot.peakActive, 2);
  assert.equal(snapshot.work.cli.finished, 1);
});

test('client disconnect does not finish still-running publication work', () => {
  const { activity, time } = fixture();
  const res = response();
  const handlerDone = activity.observeRequest({ method: 'POST' }, res, 'publish');
  time(10);
  res.emit('close');
  assert.equal(activity.snapshot().active, 1);
  time(30);
  handlerDone(); handlerDone();
  const snapshot = activity.snapshot();
  assert.equal(snapshot.busyNs, '30');
  assert.equal(snapshot.requests['POST:publish'].aborted, 1);
  assert.equal(snapshot.requests['POST:publish'].finished, 1);
});

test('handler return waits for response flush and finish/close count only once', () => {
  const { activity, time } = fixture();
  const res = response();
  const handlerDone = activity.observeRequest({ method: 'GET' }, res, 'qq-accounts');
  handlerDone();
  time(20);
  assert.equal(activity.snapshot().active, 1);
  res.writableFinished = true;
  res.emit('finish'); res.emit('close');
  assert.equal(activity.snapshot().requests['GET:qq-accounts'].finished, 1);
});

test('anonymous health is separate, detailed health and background work remain busy', () => {
  const { activity, time } = fixture();
  const res = response();
  const handlerDone = activity.observeRequest({ method: 'GET' }, res, 'health');
  time(10); handlerDone(); res.writableFinished = true; res.emit('finish');
  assert.equal(activity.snapshot().busyNs, '0');
  assert.equal(requestRoute('GET', '/health', true), 'health-detail');
  const login = activity.beginWork('weibo-login');
  time(100);
  assert.equal(activity.snapshot().active, 1);
  login();
  assert.equal(activity.snapshot().busyNs, '90');
});

test('connection hold time includes idle keep-alive', () => {
  const { activity, time } = fixture();
  const socket = new EventEmitter();
  activity.observeConnection(socket);
  time(40); socket.emit('close'); socket.emit('close');
  assert.equal(activity.snapshot().connectionBusyNs, '40');
  assert.equal(activity.snapshot().connections, 0);
});

test('all labels are allowlisted and inputs never appear in output', () => {
  const { activity } = fixture();
  assert.equal(requestRoute('POST', '/posts/123?secret=private'), 'publish');
  assert.equal(requestRoute('GET', '/accounts/qq/private-account/login-status'), 'qq-login-status');
  assert.equal(requestRoute('GET', 'http://['), 'other');
  assert.equal(requestRoute('GET', new URL('http://social-publisher/accounts/weibo/session-status?private=hidden')), 'weibo-session-status');
  for (let index = 0; index < 1000; index++) activity.beginWork(`private-${index}`)();
  const res = response();
  activity.observeRequest({ method: 'PRIVATE' }, res, '/private-value')();
  res.emit('finish');
  const snapshot = activity.snapshot();
  assert.deepEqual(Object.keys(snapshot.work), ['other']);
  assert.deepEqual(Object.keys(snapshot.requests), ['OTHER:other']);
  assert.equal(JSON.stringify(snapshot).includes('private'), false);
});

test('nanosecond counters remain exact and snapshots never retain mutable internal rows', () => {
  const { activity, time } = fixture();
  const first = activity.beginWork('cli');
  time(9_007_199_254_740_993n);
  first();
  const snapshot = activity.snapshot();
  assert.equal(snapshot.work.cli.durationNs, '9007199254740993');
  snapshot.work.cli.finished = 1000;
  const second = activity.beginWork('cli');
  time(9_007_199_254_741_003n);
  second();
  assert.equal(activity.snapshot().work.cli.finished, 2);
  assert.equal(activity.snapshot().work.cli.durationNs, '9007199254741003');
  assert.equal(activity.snapshot().work.cli.maxDurationNs, '9007199254740993');
  assert.doesNotThrow(() => JSON.stringify(activity.snapshot()));
});

test('summary output is bounded to a minute and errors never escape to business', () => {
  const { activity, records, time } = fixture();
  activity.flush('start');
  time(59_999_999_999n); activity.flush();
  assert.equal(records.length, 1);
  time(60_000_000_000n); activity.flush();
  assert.equal(records.length, 2);
  const failed = createActivityMonitor({ enabled: true, emit: () => { throw new Error('fixture'); } });
  assert.doesNotThrow(() => failed.flush('start'));
  assert.equal(failed.snapshot().emitFailures, 1);
});

test('disabled observers attach no listeners or retained work', () => {
  const records = [];
  const activity = createActivityMonitor({ emit: row => records.push(row) });
  const res = response();
  activity.observeRequest({ method: 'GET' }, res, 'qq-accounts')();
  activity.beginWork('cli')();
  activity.flush('start');
  assert.equal(res.eventNames().length, 0);
  assert.equal(Object.keys(activity.snapshot().work).length, 0);
  assert.equal(records.length, 0);
});
