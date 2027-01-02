// Run only through tools/tests/social-publishing-mysql.ps1: synthetic, empty, network-isolated MySQL.
import assert from 'node:assert/strict';
import mysql from 'mysql2/promise';
import { confirmTiebaNotPosted, tiebaPublicationGate } from './tieba-publication.mjs';
import { createPublishTaskRunner, publicationSql } from './publish-task.mjs';
import { WeiboAuthenticationError } from './weibo-web.mjs';

if (process.env.PUBLICATION_MYSQL_FIXTURE !== 'network-none-tmpfs') {
  throw new Error('An explicitly isolated MySQL fixture is required');
}
const config = { host: '127.0.0.1', port: 3306, user: 'root', password: '',
  database: 'gying_publication_fixture', connectionLimit: 4 };
const db = mysql.createPool(config);
const results = [];
const seed = (id, status = 'PENDING') => db.query(
  'INSERT INTO social_post_log (id, platform, status) VALUES (?, ?, ?)', [id, 'WEIBO', status]);
const read = async id => (await db.query(publicationSql.state, [id]))[0][0];
const success = async (_, beforeSend) => {
  await beforeSend();
  return { platform: 'WEIBO', externalUrl: 'https://example.invalid/fixture-post' };
};
async function run(name, work) {
  await work(); results.push(name); console.log('PASS ' + name);
}
try {
  const [[identity]] = await db.query('SELECT @@hostname AS hostname');
  assert.equal(identity.hostname, 'gying-publication-fixture', 'Never write to a non-fixture server');
  const [tables] = await db.query('SHOW TABLES');
  assert.equal(tables.length, 0, 'Fixture schema must be empty; no existing data may be reused or removed');
  await db.query(`CREATE TABLE social_post_log (
    id BIGINT UNSIGNED NOT NULL PRIMARY KEY, platform VARCHAR(30) NOT NULL,
    status VARCHAR(30) NOT NULL DEFAULT 'PENDING', external_url VARCHAR(2000),
    target_id BIGINT, resource_link_id BIGINT, movie_id VARCHAR(80), error_message VARCHAR(1000), posted_at DATETIME, updated_at DATETIME
  ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci`);

  await run('only approved, usable admin links may skip automated collection checks', async () => {
    const [rows] = await db.query(`WITH candidates AS (
      SELECT 'admin' AS movie_id, 'ADMIN_MANUAL' AS source, 'QUARK' AS provider, 'https://pan.quark.cn/s/test_only' AS url
      UNION ALL SELECT 'imported', 'ADMIN_MANUAL', 'BAIDU', 'https://pan.baidu.com/s/test_only'
      UNION ALL SELECT 'fragment', 'ADMIN_MANUAL', 'XUNLEI', 'https://pan.xunlei.com/s/test_only?pwd=Test#folder'
      UNION ALL SELECT 'forged', 'ADMIN_MANUAL', 'QUARK', 'https://pan.quark.cn.example.invalid/s/test_only'
      UNION ALL SELECT 'duplicate', 'ADMIN_MANUAL', 'QUARK', 'https://pan.quark.cn/s/test_only'
      UNION ALL SELECT 'reported', 'ADMIN_MANUAL', 'QUARK', 'https://pan.quark.cn/s/test_only'
      UNION ALL SELECT 'pending', 'ADMIN_MANUAL', 'QUARK', 'https://pan.quark.cn/s/test_only'
      UNION ALL SELECT 'user', 'USER', 'QUARK', 'https://pan.quark.cn/s/test_only'
      UNION ALL SELECT 'unchecked', 'RESOURCE_HUB', 'QUARK', 'https://pan.quark.cn/s/test_only'
      UNION ALL SELECT 'verified', 'RESOURCE_HUB', 'QUARK', 'https://pan.quark.cn/s/test_only'
    ), rl AS (
      SELECT candidates.*, 'DISK' AS type, 'ACTIVE' AS status, NULL AS deleted_at, 'NORMAL' AS link_status,
        movie_id <> 'admin' AS auto_collected, movie_id <> 'pending' AS audit_status, movie_id = 'reported' AS report_count,
        IF(movie_id = 'verified', NOW(), NULL) AS validated_at, NULL AS source_ref, NULL AS last_check_error
      FROM candidates
    ), l AS (
      SELECT movie_id, 1 AS id, 2 AS target_id, NULL AS external_url, NULL AS posted_at FROM candidates
    ), m AS (SELECT 'ACTIVE' AS status, NULL AS deleted_at),
    social_post_log AS (SELECT 'duplicate' AS movie_id, 2 AS target_id, 3 AS id)
    SELECT rl.movie_id, ${publicationSql.eligible} AS eligible
    FROM rl JOIN l ON l.movie_id = rl.movie_id CROSS JOIN m ORDER BY rl.movie_id`);
    assert.deepEqual(rows.filter(r => r.eligible === 1).map(r => r.movie_id), ['admin', 'fragment', 'imported', 'verified']);
  });

  await run('40 independent MySQL connections claim a log only once', async () => {
    await seed(1);
    const connections = [];
    try {
      const { connectionLimit, ...connectionConfig } = config;
      const opened = await Promise.allSettled(Array.from({ length: 40 }, async () => {
        const connection = await mysql.createConnection(connectionConfig);
        connections.push(connection);
        return connection;
      }));
      assert.ok(opened.every(result => result.status === 'fulfilled'), 'All fixture connections must open');
      const ids = await Promise.all(connections.map(async connection =>
        (await connection.query('SELECT CONNECTION_ID() AS id'))[0][0].id));
      assert.equal(new Set(ids).size, 40);
      let sends = 0;
      const responses = await Promise.all(connections.map(connection => createPublishTaskRunner({
        db: connection, async work(id, beforeSend) {
          await beforeSend(); sends++;
          await new Promise(resolve => setTimeout(resolve, 50));
          return { platform: 'WEIBO', externalUrl: 'https://example.invalid/fixture-concurrent' };
        },
      })(1)));
      assert.equal(sends, 1);
      assert.equal((await read(1)).status, 'POSTED');
      assert.ok(responses.every(response => !response.retryable));
      assert.ok(responses.some(response => response.ok && !response.reused));
      assert.equal(responses.filter(response => !response.reused).length, 1);
    } finally {
      await Promise.all(connections.map(connection => connection.end()));
    }
  });

  await run('pre-send preparation failure can be safely claimed by a fresh runner', async () => {
    await seed(2);
    const failed = await createPublishTaskRunner({ db, work: async () => {
      throw new Error('Fixture preparation failed before sending');
    } })(2);
    assert.equal(failed.status, 'PREPARE_FAILED'); assert.equal(failed.retryable, true);
    const retried = await createPublishTaskRunner({ db, work: success })(2);
    assert.equal(retried.status, 'POSTED'); assert.equal(retried.ok, true);
  });

  await run('an external timeout is UNKNOWN and cannot be replayed after restart', async () => {
    await seed(3);
    let sends = 0;
    const failed = await createPublishTaskRunner({ db, work: async (_, beforeSend) => {
      await beforeSend(); sends++; throw new Error('Fixture external acknowledgement lost');
    } })(3);
    assert.equal(failed.status, 'UNKNOWN'); assert.equal(failed.retryable, false);
    const reused = await createPublishTaskRunner({ db, work: async () => { sends++; } })(3);
    assert.equal(reused.status, 'UNKNOWN'); assert.equal(reused.blocked, true); assert.equal(sends, 1);
  });

  await run('definite login rejection preserves a safely retryable existing log in actual SQL', async () => {
    await seed(4);
    const failed = await createPublishTaskRunner({ db, work: async (_, beforeSend) => {
      await beforeSend(); throw new WeiboAuthenticationError('Fixture login rejection', true);
    } })(4);
    assert.equal(failed.status, 'PREPARE_FAILED'); assert.equal(failed.authenticationRequired, true);
    assert.match((await read(4)).error_message, /^\[WEIBO_AUTH_REQUIRED\]/);
    assert.equal((await createPublishTaskRunner({ db, work: success })(4)).status, 'POSTED');
  });

  await run('in-flight, legacy failure and unfamiliar states stay protected in actual SQL', async () => {
    let sends = 0;
    const statuses = ['PREPARING', 'PUBLISHING', 'UNKNOWN', 'FAILED', 'FUTURE_STATE', 'POSTED'];
    for (const [i, status] of statuses.entries()) {
      const id = i + 10;
      await seed(id, status);
      const response = await createPublishTaskRunner({ db, work: async () => { sends++; } })(id);
      assert.equal(response.status, status); assert.equal(response.retryable, false);
      assert.equal(response.ok, status === 'POSTED'); assert.equal((await read(id)).status, status);
    }
    assert.equal(sends, 0);
  });

  await run('a committed POSTED result survives a lost write acknowledgement', async () => {
    await seed(30);
    const lostAckDb = { async query(sql, values) {
      const result = await db.query(sql, values);
      if (sql === publicationSql.posted) throw new Error('Fixture POSTED acknowledgement lost');
      return result;
    } };
    const response = await createPublishTaskRunner({ db: lostAckDb, work: success })(30);
    assert.equal(response.status, 'POSTED'); assert.equal(response.ok, true);
    assert.equal((await read(30)).external_url, 'https://example.invalid/fixture-post');
  });

  await run('a lost PUBLISHING acknowledgement prevents the external call and blocks replay', async () => {
    await seed(31);
    let sends = 0;
    const lostAckDb = { async query(sql, values) {
      const result = await db.query(sql, values);
      if (sql === publicationSql.start) throw new Error('Fixture PUBLISHING acknowledgement lost');
      return result;
    } };
    const response = await createPublishTaskRunner({ db: lostAckDb, work: async (_, beforeSend) => {
      await beforeSend(); sends++;
    } })(31);
    assert.equal(sends, 0); assert.equal(response.status, 'UNKNOWN'); assert.equal(response.retryable, false);
    assert.equal((await read(31)).status, 'UNKNOWN');
  });
  await db.query(`CREATE TABLE social_publish_target (
    id BIGINT PRIMARY KEY, platform VARCHAR(30), account_key VARCHAR(30), target_ref VARCHAR(60), enabled TINYINT,
    auto_post_enabled TINYINT, template VARCHAR(500)
  ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci`);
  await db.query("INSERT INTO social_publish_target VALUES (7,'TIEBA','default','测试',1,0,NULL)");
  await db.query(`CREATE TABLE movie_metadata (
    id VARCHAR(80) PRIMARY KEY, status VARCHAR(20) DEFAULT 'ACTIVE', deleted_at DATETIME
  ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci`);
  await db.query(`CREATE TABLE resource_link (
    id BIGINT PRIMARY KEY, movie_id VARCHAR(80), provider VARCHAR(30), url VARCHAR(500), code VARCHAR(20),
    source VARCHAR(30), source_ref VARCHAR(100), auto_collected TINYINT, validated_at DATETIME, deleted_at DATETIME,
    status VARCHAR(20) DEFAULT 'ACTIVE', link_status VARCHAR(20) DEFAULT 'NORMAL', audit_status TINYINT DEFAULT 1,
    type VARCHAR(30) DEFAULT 'DISK', report_count INT DEFAULT 0, last_check_error VARCHAR(500)
  ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci`);
  const checked = { target_id: 7, target_ref: '测试', resource_link_id: 9, movie_id: 'film', error_message: null,
    auto_post_enabled: 0, template: null, provider: 'QUARK', resource_source: 'ADMIN_MANUAL',
    resource_url: 'https://pan.quark.cn/s/Test_id', resource_code: 'Ab42' };
  await db.query("INSERT INTO movie_metadata (id) VALUES ('film'), ('race')");
  await db.query(`INSERT INTO resource_link (id, movie_id, provider, url, code, source) VALUES
    (9, 'film', 'QUARK', ?, ?, 'ADMIN_MANUAL'), (10, 'race', 'QUARK', ?, ?, 'ADMIN_MANUAL')`,
    [checked.resource_url, checked.resource_code, checked.resource_url, checked.resource_code]);
  const review = { targetId: 7, confirmedNotPosted: true, confirmedForum: '测试', expectedUpdatedAt: '2020-01-02 03:04:05' };
  const close = (id, changes = {}) => confirmTiebaNotPosted(db, id, { ...review, ...changes }, '测试');
  await run('only one verified Tieba review can close a stale UNKNOWN without replay or a fresh cooldown', async () => {
    await db.query(`INSERT INTO social_post_log (id,target_id,platform,status,error_message,updated_at)
      VALUES (41,7,'TIEBA','UNKNOWN','[DAILY_SYNC] unconfirmed',?)`, [review.expectedUpdatedAt]);
    assert.deepEqual(await tiebaPublicationGate(db), { status: 'UNKNOWN', logId: 41 });
    for (const mismatch of [{ confirmedNotPosted: false }, { confirmedNotPosted: 'true' }, { targetId: 8 },
      { confirmedForum: '其他' }, { expectedUpdatedAt: '2020-01-02 03:04:04' }]) {
      assert.equal(await close(41, mismatch), false);
    }
    assert.equal(await close(3), false);
    assert.equal((await read(41)).status, 'UNKNOWN');
    const attempts = await Promise.all([close(41), close(41)]);
    assert.equal(attempts.filter(Boolean).length, 1);
    const closed = await read(41);
    assert.equal(closed.status, 'FAILED');
    assert.match(closed.error_message, /^\[TIEBA_NOT_POSTED\].*2020-01-02 03:04:05.*unconfirmed/);
    assert.deepEqual(await tiebaPublicationGate(db), { status: 'CLEAR' });
    const result = await createPublishTaskRunner({ db, work: () => assert.fail('never retry') })(41);
    assert.equal(result.status, 'FAILED'); assert.equal(result.retryable, false);
  });

  await run('only an explicit versioned Tieba review can claim the exact UNKNOWN once', async () => {
    process.env.TIEBA_FORUM = '测试';
    const input = { ...review, movieId: 'film', resourceId: 9 };
    await db.query(`INSERT INTO social_post_log (id,target_id,platform,status,updated_at,movie_id,resource_link_id)
      VALUES (45,7,'TIEBA','UNKNOWN',?,'film',9)`, [review.expectedUpdatedAt]);
    let sent = 0;
    const publish = createPublishTaskRunner({ db, work: async (id, start, forum, owned, daily, reviewInput) => {
      assert.deepEqual(reviewInput, input);
      assert.equal((await read(id)).status, 'PREPARING');
      await start(checked); sent++;
      return { platform: 'TIEBA', externalUrl: 'https://example.invalid/p/1' };
    } });
    const attempt = changes => publish(45, '测试', false, false, { ...input, ...changes });
    assert.equal((await publish(45, '测试')).status, 'UNKNOWN');
    for (const mismatch of [{ confirmedNotPosted: false }, { confirmedForum: '其他' }, { targetId: 8 },
      { expectedUpdatedAt: '2020-01-02 03:04:04' }, { movieId: 'Film' }, { resourceId: 10 }]) {
      assert.equal((await attempt(mismatch)).status, 'REVIEW_REQUIRED');
    }
    await db.query("UPDATE social_post_log SET external_url='https://example.invalid' WHERE id=45");
    assert.equal((await attempt()).status, 'REVIEW_REQUIRED');
    await db.query("UPDATE social_post_log SET external_url=NULL WHERE id=45");
    const results = await Promise.all([attempt(), attempt()]);
    assert.equal(results.filter(r => r.status === 'POSTED').length, 1);
    assert.equal(sent, 1);
    await db.query("UPDATE social_post_log SET updated_at=NOW()-INTERVAL 2 HOUR WHERE id=45");
  });

  await run('Tieba keeps cooldown, in-flight attempts, other unknowns and external evidence protected', async () => {
    await db.query(`INSERT INTO social_post_log (id,target_id,platform,status,updated_at) VALUES
      (42,7,'TIEBA','POSTED',NOW() - INTERVAL 30 MINUTE),
      (43,7,'TIEBA','PREPARE_FAILED',NOW()), (44,7,'TIEBA','PENDING',NOW())`);
    const recent = await tiebaPublicationGate(db);
    assert.equal(recent.status, 'COOLDOWN'); assert.equal(recent.logId, 42);
    assert.ok(recent.retryAfterSeconds > 0 && recent.retryAfterSeconds <= 1800);
    await db.query("UPDATE social_post_log SET updated_at=NOW()-INTERVAL 1 HOUR WHERE id=42");
    assert.equal((await tiebaPublicationGate(db)).status, 'CLEAR');
    await db.query("UPDATE social_post_log SET status='FAILED', updated_at=NOW() WHERE id=43");
    assert.equal((await tiebaPublicationGate(db)).status, 'COOLDOWN');
    for (const status of ['PREPARING', 'PUBLISHING']) {
      await db.query("UPDATE social_post_log SET status=?, updated_at=? WHERE id=43", [status, review.expectedUpdatedAt]);
      assert.equal(await close(43), false);
      assert.deepEqual(await tiebaPublicationGate(db), { status, logId: 43 });
      assert.equal((await tiebaPublicationGate(db, 43)).status, 'CLEAR');
    }
    await db.query("UPDATE social_post_log SET status='UNKNOWN', updated_at=?, external_url='https://example.invalid/p/1' WHERE id=44",
      [review.expectedUpdatedAt]);
    assert.equal(await close(44), false);
    await db.query("UPDATE social_post_log SET posted_at=NOW(), external_url=NULL WHERE id=44");
    assert.equal(await close(44), false);
    assert.deepEqual(await tiebaPublicationGate(db), { status: 'UNKNOWN', logId: 44 });
    assert.equal((await read(43)).status, 'PUBLISHING');
  });
  await run('Tieba rejects edits from another connection between the last read and the guarded UPDATE', async () => {
    const bound = { ...checked, movie_id: 'race', resource_link_id: 10 };
    await db.query("INSERT INTO social_post_log (id,target_id,platform,movie_id,resource_link_id) VALUES (46,7,'TIEBA','race',10)");
    const worker = await db.getConnection();
    let sends = 0;
    try {
      for (const edit of [{ url: checked.resource_url.toLowerCase() }, { code: 'ab42' }, { report_count: 1 }]) {
        await db.query('UPDATE resource_link SET url=?, code=?, report_count=0 WHERE id=10',
          [bound.resource_url, bound.resource_code]);
        const publish = createPublishTaskRunner({ db: worker, work: async (_, start) => {
          const [[current]] = await worker.query(publicationSql.resource, [10]);
          assert.equal(current.resource_url, bound.resource_url);
          assert.equal(current.resource_code, bound.resource_code);
          // The worker is checked out, so the pool commits this change on a different connection.
          await db.query('UPDATE resource_link SET url=?, code=?, report_count=? WHERE id=10',
            [edit.url ?? bound.resource_url, edit.code ?? bound.resource_code, edit.report_count ?? 0]);
          await start(bound);
          sends++;
          return { platform: 'TIEBA' };
        } });
        assert.equal((await publish(46)).status, 'PREPARE_FAILED');
        assert.match((await read(46)).error_message, /Tieba selection changed before publication/);
      }
      assert.equal(sends, 0);
    } finally {
      worker.release();
    }
  });
  console.log(JSON.stringify({ suite: 'isolated-mysql-publication', passed: results.length, failed: 0 }));
} finally {
  await db.end();
}
