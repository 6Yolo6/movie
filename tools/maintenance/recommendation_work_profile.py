"""Compare recommendation work on the live JRE with a reviewed single-class overlay."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import struct
import subprocess
import time
import uuid

from work_profile_matrix import validate_matrix
from heap_policy_compare import digest, inspect, policy_options, run


KIND = 'catalog-recommendation-work'
JAR = 'movie-backend-0.0.1-SNAPSHOT.jar'
CLASS_PREFIX = 'CatalogRecommendationEngine'
CASE_NAMES = ('cold-start', 'personalized', 'personalized-constrained', 'personalized-wide', 'empty')
MAX_SCORE_ULPS = 8


def candidate_manifest(classes):
    paths = sorted(classes.rglob('*.class'))
    if not paths or len(paths) > 12 or any(path.parent.relative_to(classes).as_posix() != 'com/gying/movie/service/impl'
                                           or not (path.name == CLASS_PREFIX + '.class' or path.name.startswith(CLASS_PREFIX + '$')) for path in paths):
        raise ValueError('Only the reviewed recommendation class may override the live application')
    for path in paths:
        content = path.read_bytes()
        if not 8 <= len(content) <= 2 * 1024 ** 2 or content[:4] != b'\xca\xfe\xba\xbe' or struct.unpack('>HH', content[4:8]) != (0, 61):
            raise ValueError('Only bounded Java 17 recommendation classes may be used')
    return {path.relative_to(classes).as_posix(): digest(path) for path in paths}


def validate_catalog(path):
    rows = json.loads(path.read_text(encoding='utf-8'))
    if not isinstance(rows, list) or not 40 <= len(rows) <= 50000:
        raise ValueError('A bounded public JDBC row projection is required')
    for row in rows:
        if not isinstance(row, dict) or not isinstance(row.get('id'), str) or any(row.get(field) is not None and not isinstance(row[field], str)
                for field in ('genres', 'actors', 'directors', 'regions', 'languages')):
            raise ValueError('Use the raw JDBC projection, not decoded array fields')
    if len({row['id'] for row in rows}) != len(rows):
        raise ValueError('Public catalog IDs must be unique')
    return len(rows)


def output_comparison(before, after):
    differences = []
    failed = []
    def visit(left, right, path):
        if type(left) is not type(right):
            failed.append('/'.join(map(str, path)))
        elif isinstance(left, dict):
            if set(left) != set(right):
                failed.append('/'.join(map(str, path)))
            else:
                for key in left:
                    visit(left[key], right[key], path + (key,))
        elif isinstance(left, list):
            if len(left) != len(right):
                failed.append('/'.join(map(str, path)))
            else:
                for index, (old, new) in enumerate(zip(left, right)):
                    visit(old, new, path + (index,))
        elif isinstance(left, float):
            if not math.isfinite(left) or not math.isfinite(right):
                failed.append('/'.join(map(str, path)))
            elif left == right and math.copysign(1, left) == math.copysign(1, right):
                return
            elif left == right:
                failed.append('/'.join(map(str, path)))
            elif ((len(path) == 2 and path[1] == 'score') or
                  (len(path) == 3 and path[1] == 'signals' and path[2] in ('content', 'collaborative'))):
                ulps = abs(left - right) / math.ulp(max(abs(left), abs(right)))
                differences.append({'path': '/'.join(map(str, path)), 'ulps': ulps})
                if ulps > MAX_SCORE_ULPS:
                    failed.append('/'.join(map(str, path)))
            else:
                failed.append('/'.join(map(str, path)))
        elif left != right:
            failed.append('/'.join(map(str, path)))
    visit(before, after, ())
    return {'passed': not failed, 'failedPaths': failed[:20], 'scoreFloatDifferences': differences,
            'maxScoreUlps': max((item['ulps'] for item in differences), default=0)}


def compare(rows, repeats, samples, equivalence=None):
    if repeats not in (1, 3):
        raise ValueError('Recommendation requires one or three pairs')
    validate_matrix(rows, CASE_NAMES, repeats=repeats, samples=samples)
    pairs = []
    for iteration in range(1, repeats + 1):
        arms = {row['mode']: row for row in rows if row['round'] == iteration}
        old, new = arms['baseline'], arms['candidate']
        cases = []
        for before, after in zip(old['cases'], new['cases']):
            limit = max(2, before['p95Ms'] * .05)
            if len(before['firstOutput']) != before['returned'] or len(after['firstOutput']) != after['returned']:
                raise ValueError('The complete first output must match the returned work count')
            outputs = output_comparison(before['firstOutput'], after['firstOutput'])
            cases.append({'case': before['case'], 'digestEqual': before['responseDigest'] == after['responseDigest'],
                          'outputComparison': outputs,
                          'serializationDifferenceExplained': ((before['responseDigest'] == after['responseDigest'] and before['responseBytes'] == after['responseBytes'])
                                                               or bool(outputs['scoreFloatDifferences'])),
                          'responseBytesEqual': before['responseBytes'] == after['responseBytes'],
                          'returnedEqual': before['returned'] == after['returned'],
                          'p95Passed': after['p95Ms'] <= before['p95Ms'] + limit,
                          'p95RegressionMs': after['p95Ms'] - before['p95Ms'], 'allowedRegressionMs': limit,
                          'cpuRatio': after['processCpuMsPerRequest'] / before['processCpuMsPerRequest'],
                          'allocationRatio': after['threadAllocatedBytesPerRequest'] / before['threadAllocatedBytesPerRequest'],
                          'allocationTarget': .8,
                          'allocationPassed': after['threadAllocatedBytesPerRequest'] <= before['threadAllocatedBytesPerRequest'] * .8})
        pairs.append({'round': iteration, 'cases': cases})
    exact = bool(equivalence and equivalence.get('complete') and equivalence.get('bitExactSameProcessPassed')
                 and equivalence.get('requests') == rows[0]['requests'] and equivalence.get('rows') == rows[0]['rows']
                 and equivalence.get('java') == rows[0]['java']
                 and [item['case'] for item in equivalence.get('comparisons', [])] == list(CASE_NAMES)
                 and all(item.get('bitExact') and item.get('replays', 0) >= 3 for item in equivalence['comparisons']))
    correctness = exact and all(case['outputComparison']['passed'] and case['returnedEqual'] and case['serializationDifferenceExplained']
                                for pair in pairs for case in pair['cases'])
    performance = all(case['p95Passed'] and case['cpuRatio'] <= 1.05 and case['allocationPassed'] for pair in pairs for case in pair['cases'])
    sufficient = repeats == 3 and samples >= 50
    return {'pairs': pairs, 'bitExactSameProcessPassed': exact, 'correctnessPassed': correctness, 'sufficientSamples': sufficient,
            'performancePassed': performance, 'screenPassed': sufficient and correctness and performance, 'fullFixtureGatePassed': False,
            'productionReady': False}


def owned(identifier, run_id):
    facts = inspect(identifier)
    labels = facts['Config']['Labels'] or {}
    if facts['Id'] != identifier or labels.get('com.gying.fixture') != KIND or labels.get('com.gying.fixture.run') != run_id:
        raise RuntimeError('Recommendation fixture ownership differs')
    if facts['HostConfig']['NetworkMode'] != 'none' or facts['HostConfig']['Privileged'] or facts['HostConfig']['PortBindings']:
        raise RuntimeError('Recommendation fixture must be isolated without privileged access or host ports')
    if facts['HostConfig']['Memory'] != 1024 ** 3 or facts['HostConfig']['NanoCpus'] != 4 * 10 ** 9:
        raise RuntimeError('Recommendation fixture resource budget differs')
    if any(mount['Type'] != 'bind' for mount in facts['Mounts']):
        raise RuntimeError('Recommendation fixture must not create persistent volumes')
    return facts


def run_probe(image, mode, iteration, arm, classes, frozen, candidate, samples, warmups, profile, cleanup):
    run_id = uuid.uuid4().hex[:12]
    identifier = None
    options = policy_options('baseline', 'free-ratio', 60000)
    classpath = '/probe:' + ('/candidate:' if mode == 'candidate' else '') + '/app/' + JAR + ':/app/lib/*'
    command = ['docker', 'create', '--pull', 'never', '--network', 'none', '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
               '--user', '10001:10001', '--memory', '1g', '--cpus', '4', '--pids-limit', '128',
               '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id,
               '--tmpfs', '/tmp:rw,nosuid,size=64m', '--mount', 'type=bind,source=' + str(classes) + ',target=/probe,readonly',
               '--mount', 'type=bind,source=' + str(frozen) + ',target=/input.json,readonly', '--mount', 'type=bind,source=' + str(arm) + ',target=/results']
    if mode in ('candidate', 'equivalence'):
        command += ['--mount', 'type=bind,source=' + str(candidate) + ',target=/candidate,readonly']
    arguments = ['/input.json', '/results', str(samples), str(warmups), str(profile).lower()]
    if mode == 'equivalence':
        arguments[4] = 'equivalence'
        arguments += ['/app/' + JAR, '/candidate']
    command += ['--entrypoint', 'java', image, *options,
                '-Xlog:gc:file=/results/gc.log:time,uptimemillis,level,tags:filecount=1,filesize=4m', '-cp', classpath,
                'com.gying.movie.service.impl.CatalogRecommendationWorkProfile', *arguments]
    try:
        identifier = run(command)
        owned(identifier, run_id)
        run(['docker', 'start', identifier])
        started = time.monotonic()
        while owned(identifier, run_id)['State']['Running']:
            if time.monotonic() - started > 1200:
                raise RuntimeError('Recommendation fixture exceeded twenty-minute budget')
            time.sleep(10)
            print(json.dumps({'mode': mode, 'round': iteration, 'elapsedSeconds': round(time.monotonic() - started, 1)}), flush=True)
        logs = subprocess.run(['docker', 'logs', identifier], capture_output=True, timeout=15)
        (arm / 'java.log').write_bytes(logs.stdout + logs.stderr)
        state = owned(identifier, run_id)['State']
        if state['ExitCode'] != 0 or state['OOMKilled']:
            raise RuntimeError('Recommendation fixture failed; inspect java.log')
        filename = 'equivalence.json' if mode == 'equivalence' else 'result.json'
        row = json.loads((arm / filename).read_text(encoding='utf-8'))
        row.update({'mode': mode, 'round': iteration, 'jvmOptions': options})
        return row
    finally:
        if identifier is not None:
            if owned(identifier, run_id)['State']['Running']:
                run(['docker', 'stop', '--time', '10', identifier])
            run(['docker', 'rm', identifier])
            removed = not run(['docker', 'ps', '-aq', '--filter', 'label=com.gying.fixture.run=' + run_id])
            cleanup.append({'id': identifier, 'runId': run_id, 'removed': removed})
            if not removed:
                raise RuntimeError('Fixture cleanup incomplete')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--runtime', type=Path, required=True)
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--samples', type=int, default=50)
    parser.add_argument('--warmups', type=int, default=10)
    parser.add_argument('--repeats', type=int, default=3)
    parser.add_argument('--profile', action='store_true')
    parser.add_argument('--candidate-classes', type=Path, required=True)
    parser.add_argument('--candidate-source', type=Path, required=True)
    args = parser.parse_args()
    if not 10 <= args.samples <= 1000 or not 1 <= args.warmups <= 30 or args.repeats not in (1, 3):
        parser.error('Use 10–1000 samples, 1–30 warmups and 1–3 pairs')
    repo = Path(run(['git', 'rev-parse', '--show-toplevel'])).resolve()
    frozen, runtime, java, candidate, source = (path.resolve(strict=True) for path in (args.input, args.runtime, args.java, args.candidate_classes, args.candidate_source))
    output = args.output.resolve()
    if output.exists() or output.is_relative_to(repo) or frozen.stat().st_size > 128 * 1024 ** 2:
        raise ValueError('Use a new external evidence directory and the bounded public catalog')
    row_count = validate_catalog(frozen)
    manifest = candidate_manifest(candidate)
    if source.stat().st_size > 256 * 1024:
        raise ValueError('Reviewed recommendation source exceeds its bound')
    source_container = inspect('gying-movie-backend-1')
    identity = {key: source_container[key] for key in ('Id', 'Image')} | {'startedAt': source_container['State']['StartedAt']}
    expected = run(['docker', 'exec', source_container['Id'], 'sha256sum', '/app/' + JAR]).split()[0]
    runtime_jar = runtime / JAR
    if digest(runtime_jar) != expected:
        raise ValueError('Existing runtime JAR differs from production')
    output.mkdir(parents=True)
    probe = repo / 'tools/benchmarks/CatalogRecommendationWorkProfile.java'
    sources = [probe, Path(__file__).resolve(), repo / 'tools/maintenance/heap_policy_compare.py',
               repo / 'tools/maintenance/work_profile_matrix.py', source]
    fingerprints = {str(path): digest(path) for path in sources}
    for path in sources:
        shutil.copyfile(path, output / ('source-' + path.name))
    source_copy = output / source.name
    shutil.copyfile(source, source_copy)
    shutil.copyfile(probe, output / probe.name)
    classes = output / 'probe-classes'
    javac = java.with_name('javac.exe' if os.name == 'nt' else 'javac')
    run([str(javac), '--release', '17', '-encoding', 'UTF-8', '-cp', os.pathsep.join((str(runtime_jar), str(runtime / 'lib/*'))), '-d', str(classes), str(probe)])
    frozen_candidate = output / 'candidate-classes'
    for relative in manifest:
        target = frozen_candidate / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(candidate / relative, target)
    if candidate_manifest(frozen_candidate) != manifest:
        raise ValueError('Candidate classes changed while freezing the experiment')
    report = {'productionIdentity': identity, 'runtimeJarSha256': expected, 'inputSha256': digest(frozen),
              'sourceCommit': run(['git', 'rev-parse', 'HEAD']).strip(), 'sourceFingerprints': fingerprints,
              'candidateClasses': manifest, 'candidateSourceSha256': digest(source_copy), 'workloadCases': list(CASE_NAMES), 'catalogRows': row_count,
              'limits': {'cpus': 4, 'memoryBytes': 1024 ** 3, 'heapMaxBytes': 512 * 1024 ** 2, 'jfrMaxBytesPerArm': 32 * 1024 ** 2},
              'complete': False, 'productionChanged': False, 'productionReady': False, 'results': [], 'cleanup': [],
              'limitations': ['Frozen public JDBC projection on the actual production JRE, not HTTP/SQL/database wait or browser latency',
                              'FeatureIndex construction is warmed once; per-request profile construction and recommendation are measured',
                              'Thread allocation measures the query thread; process CPU includes JIT, GC and probe-side equality hashing',
                              'The output digest covers every Ranked field, but JSON serialization is outside the timed recommendation call',
                              'Algorithm equality requires shared-JVM isolated class loaders with bit-exact outputs; cross-JVM score/content/collaborative drift alone is additionally bounded to eight ULPs',
                              'Metadata, identifiers, result order, reasons and all other numeric fields remain exact; no decimal rounding is performed',
                              'No forced GC, permanent cache, external account or production state is used']}
    (output / 'summary.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    try:
        equivalence_arm = output / 'equivalence'
        equivalence_arm.mkdir()
        report['sameProcessEquivalence'] = run_probe(source_container['Image'], 'equivalence', 0, equivalence_arm, classes, frozen,
                                                     frozen_candidate, args.samples, args.warmups, False, report['cleanup'])
        (output / 'summary.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        for iteration in range(1, args.repeats + 1):
            for mode in ('baseline', 'candidate') if iteration % 2 else ('candidate', 'baseline'):
                arm = output / (mode + '-' + str(iteration))
                arm.mkdir()
                row = run_probe(source_container['Image'], mode, iteration, arm, classes, frozen, frozen_candidate,
                                args.samples, args.warmups, args.profile, report['cleanup'])
                report['results'].append(row)
                print(json.dumps({'mode': mode, 'round': iteration, 'cases': [{key: case[key] for key in ('case', 'medianMs', 'threadAllocatedBytesPerRequest', 'processCpuMsPerRequest', 'returned')} for case in row['cases']]}, ensure_ascii=False), flush=True)
                (output / 'summary.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        if (candidate_manifest(frozen_candidate) != manifest or digest(runtime_jar) != expected or digest(frozen) != report['inputSha256']
                or any(digest(Path(path)) != expected_hash for path, expected_hash in fingerprints.items())):
            raise RuntimeError('Frozen input, runtime, candidate or source changed during comparison')
        report['acceptance'] = compare(report['results'], args.repeats, args.samples, report['sameProcessEquivalence'])
        report['complete'] = True
    finally:
        current = inspect(identity['Id'])
        report['productionChanged'] = identity != ({key: current[key] for key in ('Id', 'Image')} | {'startedAt': current['State']['StartedAt']})
        report['finishedAt'] = time.time()
        (output / 'summary.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if report['productionChanged']: raise RuntimeError('Production identity changed during isolated experiment')


if __name__ == '__main__': main()
