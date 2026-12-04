import assert from 'node:assert/strict';
import test from 'node:test';
import { readFileSync } from 'node:fs';
import ts from 'typescript';

const source = readFileSync(new URL('../src/app/admin/resource-hub/page.tsx', import.meta.url), 'utf8');
const syntax = ts.createSourceFile('page.tsx', source, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
let initializer;
function findNormalizer(node) {
    if (ts.isVariableDeclaration(node) && node.name.getText(syntax) === 'normalizeConfigForm') {
        initializer = node.initializer.getText(syntax);
    }
    ts.forEachChild(node, findNormalizer);
}
findNormalizer(syntax);
assert.ok(initializer);
const compiled = ts.transpileModule('const normalize = ' + initializer + ';', {
    compilerOptions: { target: ts.ScriptTarget.ES2020, module: ts.ModuleKind.CommonJS },
}).outputText;
const normalize = new Function('TMDB_SOURCE_KEYS', 'GYING_SOURCE_KEYS', compiled + '\nreturn normalize;')([], []);

test('missing server schedules use three daily disabled drafts without starting cloud writes', () => {
    const drafts = normalize({}).weeklyTransferSchedules;
    assert.deepEqual(drafts.map(schedule => schedule.typeCode), ['mv', 'tv', 'ac']);
    for (const schedule of drafts) {
        assert.equal(schedule.intervalDays, 1);
        assert.equal(schedule.maxItems, 5);
        assert.equal(schedule.enabled, false);
    }
});

test('persisted runtime schedules are not replaced by daily form defaults', () => {
    const schedules = [{ typeCode: 'tv', enabled: true, intervalDays: 14, maxItems: 3,
        nextRunAt: '2026-12-10T01:00:00', lastStatus: 'FAILED', lastTaskId: 5 }];
    assert.deepEqual(normalize({ weeklyTransferSchedules: schedules }).weeklyTransferSchedules, schedules);
    assert.deepEqual(normalize({ weeklyTransferSchedules: [] }).weeklyTransferSchedules, []);
});

test('normalization leaves the original configuration and provider settings untouched', () => {
    const config = { enabled: true, workerEnabled: true, driveWorkflows: [{ provider: 'QUARK', videoEnabled: true }] };
    const original = structuredClone(config);
    const draft = normalize(config);
    assert.deepEqual(config, original);
    assert.equal(draft.enabled, true);
    assert.equal(draft.workerEnabled, true);
    assert.equal(draft.driveWorkflows, undefined);
});
