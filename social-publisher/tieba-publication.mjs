// Independent of the browser health cache. A log with no receipt never ages out of UNKNOWN.
const closedMarker = '[TIEBA_NOT_POSTED] ';
const gateSql = `SELECT id, status,
    TIMESTAMPDIFF(SECOND, NOW(), updated_at + INTERVAL 1 HOUR) AS remaining
  FROM social_post_log
  WHERE platform='TIEBA' AND id<>?
    AND (status IN ('PREPARING','PUBLISHING','UNKNOWN')
      OR (status NOT IN ('PENDING','PREPARE_FAILED') AND updated_at > NOW() - INTERVAL 1 HOUR
        AND NOT (status='FAILED' AND posted_at IS NULL AND external_url IS NULL
          AND LEFT(COALESCE(error_message,''), ?) = ?)))
  ORDER BY (status='UNKNOWN') DESC, (status IN ('PREPARING','PUBLISHING')) DESC,
           updated_at DESC, id DESC LIMIT 1`;

export async function tiebaPublicationGate(db, ownLogId = 0) {
  const [[row]] = await db.query(gateSql, [ownLogId, closedMarker.length, closedMarker]);
  if (!row) return { status: 'CLEAR' };
  const logId = Number(row.id);
  if (['UNKNOWN', 'PREPARING', 'PUBLISHING'].includes(row.status)) return { status: row.status, logId };
  return { status: 'COOLDOWN', logId, retryAfterSeconds: Number(row.remaining) };
}

// A human reviewed the specified attempt. Close it without granting permission to resend.
function reviewed(logId, input, forum) {
  if (!Number.isSafeInteger(logId) || logId <= 0 || input?.confirmedNotPosted !== true
      || !forum || input.confirmedForum !== forum || !Number.isSafeInteger(input.targetId) || input.targetId <= 0
      || typeof input.expectedUpdatedAt !== 'string'
      || !/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/.test(input.expectedUpdatedAt)) return false;
  return true;
}

export async function confirmTiebaNotPosted(db, logId, input, forum) {
  if (!reviewed(logId, input, forum)) return false;
  const [result] = await db.execute(`UPDATE social_post_log l
    JOIN social_publish_target t ON t.id=l.target_id AND t.platform='TIEBA'
    SET l.status='FAILED', l.error_message=LEFT(CONCAT(?, '已人工核实未发出，不再重试。原记录时间 ',
      ?, ' ', COALESCE(l.error_message, '')), 1000), l.updated_at=NOW()
    WHERE l.id=? AND l.target_id=? AND l.platform='TIEBA' AND l.status='UNKNOWN'
      AND l.updated_at=? AND l.posted_at IS NULL AND l.external_url IS NULL
      AND t.account_key='default' AND BINARY t.target_ref=BINARY ?`,
    [closedMarker, input.expectedUpdatedAt, logId, input.targetId, input.expectedUpdatedAt, forum]);
  return result.affectedRows === 1;
}

// Separate from both the ordinary claim and closing a case. The reviewed attempt
// moves directly to owned preparation, never through the automatic queue.
export async function claimReviewedTieba(db, logId, input, forum) {
  if (!reviewed(logId, input, forum) || !Number.isSafeInteger(input.resourceId) || input.resourceId <= 0
      || typeof input.movieId !== 'string' || !input.movieId.trim()) return false;
  if ((await tiebaPublicationGate(db, logId)).status !== 'CLEAR') return false;
  const [result] = await db.execute(`UPDATE social_post_log l
    JOIN social_publish_target t ON t.id=l.target_id AND t.platform='TIEBA'
    SET l.status='PREPARING', l.updated_at=NOW()
    WHERE l.id=? AND l.target_id=? AND l.platform='TIEBA' AND l.status='UNKNOWN'
      AND l.updated_at=? AND l.updated_at < NOW() AND l.posted_at IS NULL AND l.external_url IS NULL
      AND l.resource_link_id=? AND BINARY l.movie_id=BINARY ?
      AND t.enabled=1 AND t.account_key='default' AND BINARY t.target_ref=BINARY ?`,
    [logId, input.targetId, input.expectedUpdatedAt, input.resourceId, input.movieId, forum]);
  return result.affectedRows === 1;
}
