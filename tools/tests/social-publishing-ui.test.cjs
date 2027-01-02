const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const ts = require('../../frontend/node_modules/typescript');
const source = fs.readFileSync(path.resolve(__dirname, '../../frontend/src/lib/socialPublishing.ts'), 'utf8');
const exported = {};
vm.runInNewContext(ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020 },
}).outputText, { exports: exported });
const {
    SOCIAL_POST_STATUSES, isTiebaShareBlocked, canRetrySocialPost, socialPostStatusColor,
    canReviewTiebaDraft, canDiscardTiebaDraft, tiebaDraftForLog, tiebaResolution,
} = exported;

test('Tieba share checks can stop an action before a queue record exists', () => {
    for (const status of ['SHARE_UNAVAILABLE', 'SHARE_CHECK_FAILED']) {
        assert.equal(isTiebaShareBlocked(status), true);
        assert.equal(canRetrySocialPost(status), false);
    }
    for (const status of [...SOCIAL_POST_STATUSES, 'CHECK_FAILED', 'CHECKED', 'SKIPPED', null]) {
        assert.equal(isTiebaShareBlocked(status), false);
    }
});

test('only pending or proven preparation failure permits retry', () => {
    for (const status of ['PENDING', 'PREPARE_FAILED']) assert.equal(canRetrySocialPost(status), true);
});

test('in-flight, uncertain, posted and legacy failed outcomes are protected', () => {
    for (const status of ['PREPARING', 'PUBLISHING', 'UNKNOWN', 'POSTED', 'FAILED']) {
        assert.equal(canRetrySocialPost(status), false, status);
    }
});

test('unknown, missing and malformed statuses fail closed', () => {
    for (const status of [undefined, null, '', 'FUTURE_STATE', 'pending', 'PENDING ', 0, {}, ['PENDING']]) {
        assert.equal(canRetrySocialPost(status), false);
    }
});

test('status colors distinguish preparation failure from uncertain outcomes', () => {
    assert.equal(socialPostStatusColor('POSTED'), 'green');
    assert.equal(socialPostStatusColor('PENDING'), 'blue');
    assert.equal(socialPostStatusColor('PREPARE_FAILED'), 'red');
    for (const status of ['PREPARING', 'PUBLISHING']) assert.equal(socialPostStatusColor(status), 'processing');
    for (const status of ['UNKNOWN', 'FAILED', 'FUTURE_STATE', undefined]) {
        assert.equal(socialPostStatusColor(status), 'orange');
    }
});

const draft = {
    logId: 41, targetId: 2, movieId: 'tmdb_example', resourceId: 820, forum: '示例', version: 'draft-3',
    status: 'PREPARE_FAILED', needsReview: false, discardable: true,
};

test('Tieba discard needs a specific confirmed pre-submit failure and the exact server version', () => {
    assert.ok(canReviewTiebaDraft(draft));
    assert.ok(canDiscardTiebaDraft(draft));
    assert.ok(canReviewTiebaDraft({ ...draft, status: 'PENDING' }));
    for (const status of [...SOCIAL_POST_STATUSES, 'FUTURE_STATE'].filter(value => value !== 'PREPARE_FAILED')) {
        assert.equal(canDiscardTiebaDraft({ ...draft, status }), false, status);
    }
    for (const edit of [{ discardable: false }, { discardable: 'true' }, { version: ' ' }, { needsReview: true },
        { needsReview: null }, { targetId: -1 }, { logId: 0 }, { resourceId: 1.1 }, { movieId: '' }, { forum: null }]) {
        assert.equal(canDiscardTiebaDraft({ ...draft, ...edit }), false);
    }
});

test('Tieba queue controls never cross target, movie, status, resource, receipt or platform boundaries', () => {
    const row = { platform: 'TIEBA', id: draft.logId, targetId: draft.targetId, status: draft.status,
        movieId: draft.movieId, resourceLinkId: draft.resourceId, queue: draft };
    assert.equal(tiebaDraftForLog(row), draft);
    for (const edit of [{ platform: 'WEIBO' }, { id: 43 }, { targetId: 8 }, { status: 'UNKNOWN' }, { movieId: 'other' },
        { resourceLinkId: 2 }, { postedAt: '2027-01-01' }, { externalUrl: 'receipt' }, { externalUrl: '' }, { queue: null }]) {
        assert.equal(tiebaDraftForLog({ ...row, ...edit }), undefined);
    }
});

test('only explicit Tieba resolutions close FAILED records and neither permits a draft operation', () => {
    for (const resolution of ['TIEBA_NOT_POSTED', 'TIEBA_DRAFT_DISCARDED']) {
        assert.equal(tiebaResolution('FAILED', resolution), resolution);
        for (const status of SOCIAL_POST_STATUSES.filter(value => value !== 'FAILED')) {
            assert.equal(tiebaResolution(status, resolution), undefined);
            assert.equal(canReviewTiebaDraft({ ...draft, status, resolution }), false);
        }
    }
    for (const reason of [null, 'CHECK_HISTORY', '[TIEBA_NOT_POSTED]', 'TIEBA_NOT_POSTED ']) {
        assert.equal(tiebaResolution('FAILED', reason), undefined);
    }
});

test('English and Chinese explain every selectable state and the retry policy', () => {
    assert.deepEqual(Array.from(SOCIAL_POST_STATUSES), [
        'PENDING', 'PREPARING', 'PUBLISHING', 'POSTED', 'PREPARE_FAILED', 'UNKNOWN', 'FAILED',
    ]);
    for (const lang of ['en', 'zh']) {
        const t = JSON.parse(fs.readFileSync(path.resolve(__dirname,
            '../../frontend/public/locales/' + lang + '/common.json'), 'utf8'));
        for (const status of SOCIAL_POST_STATUSES) assert.ok(t.socialPublishingStatus[status], lang + ': ' + status);
        for (const key of ['retryTieba', 'discardTieba', 'REVIEW_TIEBA', 'queueChanged', 'queueReview', 'queueOnly',
            'TIEBA_NOT_POSTED', 'TIEBA_DRAFT_DISCARDED', 'tiebaClosed', 'failedReview',
            'SHARE_UNAVAILABLE', 'SHARE_CHECK_FAILED', 'tiebaReviewOpen', 'CHECK_TIEBA_LINK', 'tiebaCheckFailed',
            'loadTimeout', 'reloadData', 'loadUnavailable', 'queueWaiting', 'queuePreparationFailed', 'NO_SHARE', 'findShares', 'reviewShares']) {
            assert.ok(t.automation[key]?.trim(), lang + ' automation.' + key);
        }
        for (const key of ['resourceManualSource', 'resourceManualTrusted', 'resourceManualHelp',
            'socialPublishingTiebaNext', 'socialPublishingRetryPolicy', 'socialPublishingRetryBlocked',
            'socialPublishingResultRecorded', 'socialPublishingProcessing', 'socialPublishingUnknown']) {
            assert.equal(typeof t[key], 'string');
            assert.ok(t[key].length > 0);
        }
    }
});
