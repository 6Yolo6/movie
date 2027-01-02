import { createHash } from 'node:crypto';
import { claimReviewedTieba } from './tieba-publication.mjs';
import { TiebaUncertain, configuredForum } from './tieba.mjs';
// Durable, per-log-ID publication ownership. Never hold a DB transaction across a provider call.
import { WeiboAuthenticationError, WEIBO_AUTH_REQUIRED } from './weibo-web.mjs';
export const ownedWeiboMarker = '[MANUAL_WEIBO_OWNED] ';
export const dailyMarker = '[DAILY_SYNC] ';
const markerSql = "CASE WHEN LEFT(error_message, 21) = '[MANUAL_WEIBO_OWNED] ' THEN '[MANUAL_WEIBO_OWNED] ' WHEN LEFT(error_message, 13) = '[DAILY_SYNC] ' THEN '[DAILY_SYNC] ' ELSE '' END";

export function checkDaily(row, requested, manual) {
  const marked = String(row.error_message || '').startsWith(dailyMarker);
  if (!marked && !requested) return;
  if (!requested || !marked || manual || !row.enabled || !row.auto_post_enabled || row.owned_eligible !== 1
      || row.resource_source === 'ADMIN_MANUAL'
      || !['WEIBO', 'TIEBA'].includes(row.platform) || row.target_platform !== row.platform) {
    throw new Error('Daily publication is ineligible or disabled');
  }
}

export function checkManualShare(row, confirmedOwnedWeibo) {
  const source = row.resource_source;
  if (row.platform !== 'WEIBO' && row.platform !== 'TIEBA') {
    if (source === 'ADMIN_MANUAL') throw new Error('Unsupported manual share destination');
    return;
  }
  const owned = source === 'GYING_PUBLISHED' || source === 'ADMIN_MANUAL';
  if (row.platform === 'WEIBO') {
    const marked = String(row.error_message || '').startsWith(ownedWeiboMarker);
    if (owned !== marked || owned !== confirmedOwnedWeibo) {
      throw new Error('Weibo owned resource lacks matching manual confirmation');
    }
  }
  if (!owned && source !== 'RESOURCE_HUB') throw new Error('Unsupported share source');
  if ((owned || row.platform === 'TIEBA') && (!row.enabled || row.owned_eligible !== 1)) {
    throw new Error('Selected share no longer eligible');
  }
}

export function publicationLink(row) {
  const url = row.resource_url;
  if (row.platform === 'QQ_CHANNEL') return `[查看资源](${url})`;
  if (row.platform !== 'TIEBA' && row.resource_source !== 'ADMIN_MANUAL') return url;
  // Match ShareCodeUtils.sanitize. Keep the administrator's original URL intact.
  const code = String(row.resource_code || '').trim();
  if (!/^[A-Za-z0-9]{4,8}$/.test(code)) return url;
  for (const [key, value] of new URL(url).searchParams) {
    if (value && /^(pwd|pass_?code|password)$/i.test(key)) return url;
  }
  return `${url}\n提取码：${code}`;
}

// Adjacent ASCII text, query parameters and fragments can silently change the posted share.
const linkBoundary = /[\s，。！？：；、…“”‘’（）【】《》「」『』〈〉〔〕—<>"'()\[\]]/u;
function completeTiebaLink(text, link) {
  if (!link) return false;
  let start = text.indexOf(link);
  if (start < 0) return false;
  while (start >= 0) {
    const end = start + link.length;
    if (start > 0 && text[start - 1] !== ':' && !linkBoundary.test(text[start - 1])) return false;
    if (end < text.length && !linkBoundary.test(text[end])) return false;
    start = text.indexOf(link, end);
  }
  return true;
}

export function renderPublication(row) {
  const summary = String(row.summary || '').trim() || '暂无简介';
  const chars = Array.from(summary);
  const fields = {
    title: row.title || row.movie_id,
    year: row.release_year || '',
    type: ['tv', 'series', 'show', 'drama'].includes(String(row.media_type || '').toLowerCase()) ? '剧集' : '电影',
    link: publicationLink(row),
    intro: row.platform !== 'WEIBO' && chars.length > 600 ? chars.slice(0, 599).join('') + '…' : summary,
  };
  // Expand only the template, never placeholder-like text or replacement syntax inside a value.
  const content = String(row.template || '{{title}}\n{{link}}')
    .replace(/\{\{(title|year|type|link|intro)\}\}/g, (_, key) => fields[key]);
  if (row.platform === 'TIEBA' && !completeTiebaLink(content.replace(/\r\n?/g, '\n'), fields.link)) {
    throw new Error('贴吧正文需保留完整分享链接和提取码，请用空格、换行或中文标点隔开，尚未提交帖子');
  }
  return content;
}

// An administrator's link skips collection metadata only. A manual recheck may clear an old check error.
const usableResource = `(
  (BINARY rl.source = 'ADMIN_MANUAL' OR (
    rl.source IN ('GYING_PUBLISHED', 'RESOURCE_HUB') AND rl.auto_collected = 1
    AND rl.validated_at IS NOT NULL AND (rl.source = 'RESOURCE_HUB' OR TRIM(COALESCE(rl.source_ref, '')) <> '')
  ))
  AND rl.status = 'ACTIVE' AND rl.deleted_at IS NULL AND rl.link_status = 'NORMAL'
  AND rl.audit_status = 1 AND rl.type = 'DISK' AND COALESCE(rl.report_count, 0) = 0
  AND REGEXP_LIKE(rl.url, CONCAT('^https://', CASE rl.provider
    WHEN 'QUARK' THEN 'pan[.]quark[.]cn' WHEN 'BAIDU' THEN 'pan[.]baidu[.]com'
    WHEN 'XUNLEI' THEN 'pan[.]xunlei[.]com' END, '/s/[a-zA-Z0-9_-]+([?][^[:space:]#]*)?',
    IF(rl.source = 'ADMIN_MANUAL', '(#[^[:space:]#]*)?', ''), '$'), 'c')
  AND m.deleted_at IS NULL AND COALESCE(m.status, 'ACTIVE') = 'ACTIVE'
)`;

const readyPost = `${usableResource}
  AND BINARY rl.movie_id = BINARY l.movie_id AND l.posted_at IS NULL AND l.external_url IS NULL
  AND COALESCE(rl.last_check_error, '') = ''`;
const duplicatePost = 'other.target_id = l.target_id AND other.movie_id = l.movie_id AND other.id <> l.id';

export const publicationSql = Object.freeze({
  resource: `SELECT rl.id, rl.movie_id, rl.provider, rl.source AS resource_source,
                    rl.url AS resource_url, rl.code AS resource_code
             FROM resource_link rl JOIN movie_metadata m ON m.id = rl.movie_id
             WHERE rl.id = ? AND ${usableResource}`,
  eligible: `(${readyPost} AND NOT EXISTS (SELECT 1 FROM social_post_log other WHERE ${duplicatePost}))`,
  claim: `UPDATE social_post_log SET status = 'PREPARING', error_message = NULLIF(${markerSql}, ''), updated_at = NOW()
          WHERE id = ? AND status IN ('PENDING', 'PREPARE_FAILED')`,
  start: `UPDATE social_post_log SET status = 'PUBLISHING', updated_at = NOW()
          WHERE id = ? AND status = 'PREPARING' AND platform <> 'TIEBA'`,
  // Compare the exact checked share and destination in the same statement that authorizes the click.
  startTieba: `UPDATE social_post_log l
    JOIN social_publish_target t ON t.id = l.target_id
    JOIN resource_link rl ON rl.id = l.resource_link_id
    JOIN movie_metadata m ON m.id = l.movie_id
    LEFT JOIN social_post_log other ON ${duplicatePost}
    SET l.status = 'PUBLISHING', l.updated_at = NOW()
    WHERE l.id = ? AND l.status = 'PREPARING' AND l.platform = 'TIEBA' AND t.platform = 'TIEBA'
      AND l.target_id = ? AND l.resource_link_id = ? AND BINARY l.movie_id = BINARY ?
      AND BINARY l.error_message <=> BINARY ? AND t.enabled = 1 AND BINARY t.account_key = 'default'
      AND BINARY t.target_ref = BINARY ? AND t.auto_post_enabled <=> ? AND BINARY t.template <=> BINARY ?
      AND BINARY rl.provider = BINARY ? AND BINARY rl.source = BINARY ?
      AND BINARY rl.url = BINARY ? AND BINARY rl.code <=> BINARY ?
      AND other.id IS NULL AND ${readyPost}`,
  posted: `UPDATE social_post_log SET status = 'POSTED', external_url = ?, error_message = NULL,
           posted_at = NOW(), updated_at = NOW() WHERE id = ? AND status = 'PUBLISHING'`,
  prepareFailed: `UPDATE social_post_log SET status = 'PREPARE_FAILED', error_message = CONCAT(${markerSql}, ?), updated_at = NOW()
                  WHERE id = ? AND status = 'PREPARING'`,
  authenticationRejected: `UPDATE social_post_log SET status = 'PREPARE_FAILED', error_message = CONCAT(${markerSql}, ?), updated_at = NOW()
                  WHERE id = ? AND platform = 'WEIBO' AND status = 'PUBLISHING' AND external_url IS NULL`,
  unknown: `UPDATE social_post_log SET status = 'UNKNOWN', error_message = CONCAT(${markerSql}, ?),
            external_url = COALESCE(?, external_url), updated_at = NOW()
            WHERE id = ? AND status IN ('PREPARING', 'PUBLISHING')`,
  state: `SELECT id, platform, status, external_url, error_message FROM social_post_log WHERE id = ?`,
});

const shareFields = ['id', 'movie_id', 'provider', 'resource_source', 'resource_url', 'resource_code'];
const postFields = [...shareFields, 'status', 'target_id', 'platform', 'target_platform', 'account_key', 'target_ref',
  'resource_link_id', 'auto_post_enabled', 'error_message', 'template'];

async function checkedStatus(row, verify) {
  try {
    const status = await verify(row);
    if (status === 'AVAILABLE' || status === 'UNAVAILABLE') return status;
  } catch {
    // Provider errors may contain share URLs or codes. Never forward them to a log or response.
  }
  return 'INDETERMINATE';
}

export async function checkStoredShare(db, resourceId, verify) {
  if (!Number.isSafeInteger(resourceId) || resourceId <= 0) return null;
  const [[row]] = await db.query(publicationSql.resource, [resourceId]);
  if (!row || Number(row.id) !== resourceId) return null;
  const status = await checkedStatus(row, verify);
  const [[current]] = await db.query(publicationSql.resource, [resourceId]);
  if (!current || shareFields.some(key => current[key] !== row[key])) return null;
  return { status, resourceId, movieId: row.movie_id, provider: row.provider,
    urlHash: createHash('sha256').update(row.resource_url, 'utf8').digest('hex') };
}

export async function checkTiebaShare(row, reload, verify) {
  // The editor and the remote probe both take time. Check the original log and share after each.
  const stillSelected = async () => {
    const current = await reload(row.id);
    return current?.status === 'PREPARING' && current.enabled === 1 && current.owned_eligible === 1
      && postFields.every(key => current[key] === row[key]);
  };
  if (!await stillSelected()) return 'CHANGED';
  const status = await checkedStatus(row, verify);
  if (!await stillSelected()) return 'CHANGED';
  return status;
}

const retryableStates = new Set(['PENDING', 'PREPARE_FAILED']);
const unknownMessage = 'Publication outcome is unconfirmed. Verify the platform before any retry.';

function view(row, reused) {
  const retryable = retryableStates.has(row.status);
  return { ok: row.status === 'POSTED', logId: Number(row.id), platform: row.platform,
    status: row.status, externalUrl: row.external_url || null, reused, retryable,
    blocked: !retryable && row.status !== 'POSTED',
    authenticationRequired: row.status === 'PREPARE_FAILED' && String(row.error_message || '').replace(ownedWeiboMarker, '').startsWith(WEIBO_AUTH_REQUIRED) };
}

export function createPublishTaskRunner({ db, work, onPersistenceError = () => {} }) {
  async function state(logId) {
    const [rows] = await db.query(publicationSql.state, [logId]);
    if (!rows.length) throw new Error('Social post log not found');
    return rows[0];
  }

  return async function publish(logId, confirmedForum, confirmedOwnedWeibo = false, dailySync = false, review = null) {
    if (!Number.isSafeInteger(logId) || logId <= 0) throw new Error('Invalid social post log ID');
    // A failed/uncertain claim must never be compensated by resetting someone else's row.
    if (review !== null) {
      if (confirmedOwnedWeibo || dailySync || review?.confirmedForum !== confirmedForum
          || !await claimReviewedTieba(db, logId, review, configuredForum(confirmedForum))) {
        return { ok: false, logId, status: 'REVIEW_REQUIRED', blocked: true, retryable: false };
      }
      console.info('event=tieba_reviewed_retry', logId, review.expectedUpdatedAt);
    } else {
      const [claim] = await db.query(publicationSql.claim, [logId]);
      if (claim.affectedRows !== 1) return view(await state(logId), true);
    }

    let boundaryEntered = false;
    let published;
    const beforeSend = async tieba => {
      if (boundaryEntered) throw new Error('Publication boundary was already entered');
      // Even a lost DB acknowledgement here is fail-closed, never automatically retried.
      boundaryEntered = true;
      const [started] = tieba
        ? await db.execute(publicationSql.startTieba, [logId, tieba.target_id, tieba.resource_link_id, tieba.movie_id,
          tieba.error_message, tieba.target_ref, tieba.auto_post_enabled, tieba.template,
          tieba.provider, tieba.resource_source, tieba.resource_url, tieba.resource_code])
        : await db.query(publicationSql.start, [logId]);
      if (tieba && started.affectedRows === 0) {
        // An acknowledged no-op is safe to retry. Exceptions above retain the uncertain boundary.
        boundaryEntered = false;
        throw new Error('Tieba selection changed before publication');
      }
      if (started.affectedRows !== 1) throw new Error('Publication claim is no longer owned');
    };

    try {
      // Providers must await beforeSend immediately before the irreversible request.
      published = await work(logId, beforeSend, confirmedForum, confirmedOwnedWeibo, dailySync, review);
      if (!boundaryEntered) throw new Error('Provider did not enter the publication boundary');
      const [saved] = await db.query(publicationSql.posted, [published.externalUrl || null, logId]);
      if (saved.affectedRows !== 1) throw new Error('Publication result was not persisted');
      return { ok: true, logId, platform: published.platform, externalUrl: published.externalUrl || null,
        status: 'POSTED', reused: false, retryable: false, blocked: false };
    } catch (error) {
      try {
        if (boundaryEntered && error instanceof WeiboAuthenticationError && error.rejectedBeforeAcceptance && !published) {
          await db.query(publicationSql.authenticationRejected,
            [`${WEIBO_AUTH_REQUIRED} Weibo explicitly rejected the request before acceptance; log in again`, logId]);
        } else if (boundaryEntered || error instanceof TiebaUncertain) {
          await db.query(publicationSql.unknown, [unknownMessage, published?.externalUrl || null, logId]);
        } else {
          // Only failures proven to precede the provider boundary are eligible for a retry.
          const detail = String(error?.message || 'Preparation failed').replace(/\s+/g, ' ').slice(0, 850);
          await db.query(publicationSql.prepareFailed,
            [`${error instanceof WeiboAuthenticationError ? `${WEIBO_AUTH_REQUIRED} ` : ''}Failed before publication: ${detail}`, logId]);
        }
      } catch (persistenceError) {
        // PREPARING/PUBLISHING remain non-retryable if the database is unavailable.
        onPersistenceError(persistenceError);
      }
      try {
        // A POSTED commit can succeed even if its acknowledgement is lost; don't downgrade it.
        return view(await state(logId), false);
      } catch (persistenceError) {
        onPersistenceError(persistenceError);
        return { ok: false, logId, status: 'UNKNOWN', retryable: false, blocked: true,
          reused: false, message: unknownMessage };
      }
    }
  };
}
