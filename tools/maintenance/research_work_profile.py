"""Measure request-local Research work on the live JRE, without SQL, HTTP or production changes."""
import argparse
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import time
import uuid

from work_profile_matrix import validate_matrix
from heap_policy_compare import digest, inspect, policy_options, run


KIND = 'catalog-research-work'
JAR = 'movie-backend-0.0.1-SNAPSHOT.jar'
CLASS_PREFIXES = ('CatalogResearchService', 'MovieQueryPlan')
CASE_NAMES = ('topic:太空', 'topic:时间循环', 'topic:纪录片', 'unconstrained', 'documentary-genre',
              'combined-filters', 'people', 'title', 'previous-results', 'similar', 'dense', 'details-title')


def validate_catalog(path):
    rows = json.loads(path.read_text(encoding='utf-8'))
    if not isinstance(rows, list) or not 1 <= len(rows) <= 50000:
        raise ValueError('A bounded public JDBC row projection is required')
    for row in rows:
        if not isinstance(row, dict) or 'id' not in row or any(row.get(field) is not None and not isinstance(row[field], str)
                for field in ('genres', 'actors', 'directors', 'regions', 'languages')):
            raise ValueError('Use the raw JDBC projection, not decoded array fields')
    return len(rows)


def compare(rows):
    repeats = len(rows) // 2
    names = validate_matrix(rows, CASE_NAMES, repeats=repeats, samples=rows[0]['samples'] if rows else 0,
                            allow_subset=True)
    pairs = []
    for iteration in range(1, repeats + 1):
        arms = {row['mode']: row for row in rows if row['round'] == iteration}
        old, new = arms['baseline'], arms['candidate']
        cases = []
        for before, after in zip(old['cases'], new['cases']):
            limit = max(2, before['p95Ms'] * .05)
            cases.append({'case': before['case'], 'digestEqual': before['responseDigest'] == after['responseDigest'],
                          'p95Passed': after['p95Ms'] <= before['p95Ms'] + limit,
                          'p95RegressionMs': after['p95Ms'] - before['p95Ms'], 'allowedRegressionMs': limit,
                          'cpuRatio': after['processCpuMsPerRequest'] / before['processCpuMsPerRequest'],
                          'allocationRatio': after['threadAllocatedBytesPerRequest'] / before['threadAllocatedBytesPerRequest'],
                          'allocationPassed': after['threadAllocatedBytesPerRequest'] <= before['threadAllocatedBytesPerRequest'] * .8})
        pairs.append({'round': iteration, 'cases': cases})
    matrix_complete = names == CASE_NAMES
    sufficient_samples = len(pairs) == 3 and all(row['samples'] >= 50 for row in rows)
    passed = sufficient_samples and all(case['digestEqual'] and case['p95Passed'] and case['cpuRatio'] <= 1.05
                                       and case['allocationPassed'] for pair in pairs for case in pair['cases'])
    return {'pairs': pairs, 'correctnessPassed': bool(pairs) and all(case['digestEqual'] for pair in pairs for case in pair['cases']),
            'sufficientScreenSamples': sufficient_samples, 'matrixComplete': matrix_complete, 'targetedGatePassed': passed,
            'screenPassed': matrix_complete and passed,
            'productionReady': False}


def owned(identifier, run_id):
    facts = inspect(identifier)
    labels = facts['Config']['Labels'] or {}
    if facts['Id'] != identifier or labels.get('com.gying.fixture') != KIND or labels.get('com.gying.fixture.run') != run_id:
        raise RuntimeError('Research fixture ownership differs')
    if facts['HostConfig']['NetworkMode'] != 'none' or facts['HostConfig']['Privileged'] or facts['HostConfig']['PortBindings']:
        raise RuntimeError('Research fixture must be isolated without privileged access or host ports')
    if facts['HostConfig']['Memory'] != 1024 ** 3 or facts['HostConfig']['NanoCpus'] != 4 * 10 ** 9:
        raise RuntimeError('Research fixture resource budget differs')
    if any(mount['Type'] != 'bind' for mount in facts['Mounts']):
        raise RuntimeError('Research fixture must not create persistent volumes')
    return facts


def candidate_manifest(classes):
    paths = sorted(classes.rglob('*.class'))
    if not paths or len(paths) > 12 or any(path.parent.relative_to(classes).as_posix() != 'com/gying/movie/service/impl'
                                           or not any(path.name == prefix + '.class' or path.name.startswith(prefix + '$') for prefix in CLASS_PREFIXES) for path in paths):
        raise ValueError('Only reviewed Research/plan classes may override the live application')
    for path in paths:
        content = path.read_bytes()
        if not 8 <= len(content) <= 2 * 1024 ** 2 or content[:4] != b'\xca\xfe\xba\xbe' or struct.unpack('>HH', content[4:8]) != (0, 61):
            raise ValueError('Only bounded Java 17 Research classes may be used')
    return {path.relative_to(classes).as_posix(): digest(path) for path in paths}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--runtime', type=Path, required=True)
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--samples', type=int, default=50)
    parser.add_argument('--warmups', type=int, default=10)
    parser.add_argument('--repeats', type=int, default=1)
    parser.add_argument('--profile', action='store_true')
    parser.add_argument('--candidate-classes', type=Path)
    parser.add_argument('--candidate-sources', type=Path)
    parser.add_argument('--cases', nargs='+', choices=CASE_NAMES)
    args = parser.parse_args()
    if not 10 <= args.samples <= 1000 or not 1 <= args.warmups <= 30 or not 1 <= args.repeats <= 3:
        parser.error('Use 10–1000 samples, 1–30 warmups and 1–3 pairs')
    repo = Path(run(['git', 'rev-parse', '--show-toplevel'])).resolve()
    frozen, runtime, java = (path.resolve(strict=True) for path in (args.input, args.runtime, args.java))
    output = args.output.resolve()
    if output.exists() or output.is_relative_to(repo) or frozen.stat().st_size > 128 * 1024 ** 2:
        raise ValueError('Use a new external evidence directory and the bounded public catalog')
    row_count = validate_catalog(frozen)
    if args.cases and len(set(args.cases)) != len(args.cases):
        parser.error('Workload cases must be unique')
    candidate = args.candidate_classes.resolve(strict=True) if args.candidate_classes else None
    manifest = candidate_manifest(candidate) if candidate else {}
    source_root = args.candidate_sources.resolve(strict=True) if args.candidate_sources else repo / 'backend/src/main/java/com/gying/movie/service/impl'
    application_sources = [source_root / (prefix + '.java') for prefix in CLASS_PREFIXES]
    if any(not path.is_file() or path.stat().st_size > 256 * 1024 for path in application_sources):
        raise ValueError('Reviewed bounded Research and plan source files are required')
    source = inspect('gying-movie-backend-1')
    identity = {key: source[key] for key in ('Id', 'Image')} | {'startedAt': source['State']['StartedAt']}
    expected = run(['docker', 'exec', source['Id'], 'sha256sum', '/app/' + JAR]).split()[0]
    if digest(runtime / JAR) != expected:
        raise ValueError('Existing runtime JAR differs from production')
    output.mkdir(parents=True)
    probe = repo / 'tools/benchmarks/CatalogResearchWorkProfile.java'
    sources = (probe, Path(__file__).resolve(), repo / 'tools/maintenance/work_profile_matrix.py',
               repo / 'tools/maintenance/heap_policy_compare.py',
               repo / 'tools/benchmarks/full_backend_heap_worker.py')
    fingerprints = {path.name: digest(path) for path in sources}
    for path in sources:
        shutil.copyfile(path, output / path.name)
    classes = output / 'probe-classes'
    javac = java.with_name('javac.exe' if os.name == 'nt' else 'javac')
    run([str(javac), '--release', '17', '-encoding', 'UTF-8', '-cp', os.pathsep.join((str(runtime / JAR), str(runtime / 'lib/*'))), '-d', str(classes), str(probe)])
    if candidate:
        frozen_candidate = output / 'candidate-classes'
        for relative in manifest:
            target = frozen_candidate / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(candidate / relative, target)
        if candidate_manifest(frozen_candidate) != manifest:
            raise ValueError('Candidate classes changed while freezing the experiment')
        candidate = frozen_candidate
    for path in application_sources:
        shutil.copyfile(path, output / path.name)
    report = {'productionIdentity': identity, 'runtimeJarSha256': expected, 'inputSha256': digest(frozen),
              'sourceCommit': run(['git', 'rev-parse', 'HEAD']), 'sourceFingerprints': fingerprints,
              'candidateClasses': manifest, 'applicationSourceFingerprints': {path.name: digest(path) for path in application_sources},
              'workloadCases': args.cases or list(CASE_NAMES), 'catalogRows': row_count,
              'limits': {'cpus': 4, 'memoryBytes': 1024 ** 3, 'heapMaxBytes': 512 * 1024 ** 2, 'jfrMaxBytesPerArm': 32 * 1024 ** 2},
              'complete': False, 'productionChanged': False, 'productionReady': False, 'results': [],
              'limitations': ['Frozen public JDBC projection on the actual production JRE, not HTTP/SQL/LLM performance',
                              'Thread allocation measures only the query thread; process CPU includes compiler, GC and per-sample response equality checks',
                              'JFR sample stacks are statistical attribution, not exact per-method CPU accounting',
                              'Fixed warmup count does not prove JIT convergence; compilation and GC deltas are reported',
                              'Heap/RSS include the input fixture and lazy indexes; no forced GC or permanent cache is introduced']}
    try:
        for iteration in range(1, args.repeats + 1):
            modes = ('baseline',) if candidate is None else (('baseline', 'candidate') if iteration % 2 else ('candidate', 'baseline'))
            for mode in modes:
                run_id = uuid.uuid4().hex[:12]
                arm = output / (mode + '-' + str(iteration))
                arm.mkdir()
                identifier = None
                try:
                    options = policy_options('baseline', 'free-ratio', 60000)
                    classpath = '/probe:' + ('/candidate:' if mode == 'candidate' else '') + '/app/' + JAR + ':/app/lib/*'
                    command = ['docker', 'create', '--pull', 'never', '--network', 'none', '--read-only', '--cap-drop', 'ALL',
                               '--security-opt', 'no-new-privileges', '--user', '10001:10001', '--memory', '1g', '--cpus', '4', '--pids-limit', '128',
                               '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id,
                               '--tmpfs', '/tmp:rw,nosuid,size=64m,mode=1777',
                               '--mount', 'type=bind,source=' + str(classes) + ',target=/probe,readonly',
                               '--mount', 'type=bind,source=' + str(frozen) + ',target=/input.json,readonly',
                               '--mount', 'type=bind,source=' + str(arm) + ',target=/results']
                    if mode == 'candidate':
                        command += ['--mount', 'type=bind,source=' + str(candidate) + ',target=/candidate,readonly']
                    command += ['--entrypoint', 'java', source['Image'], *options,
                                '-Xlog:gc:file=/results/gc.log:time,uptimemillis,level,tags:filecount=1,filesize=4m',
                                '-cp', classpath, 'com.gying.movie.service.impl.CatalogResearchWorkProfile', '/input.json', '/results',
                                str(args.samples), str(args.warmups), str(args.profile).lower()]
                    if args.cases:
                        command.append(','.join(args.cases))
                    identifier = run(command)
                    owned(identifier, run_id)
                    run(['docker', 'start', identifier])
                    started = time.monotonic()
                    while owned(identifier, run_id)['State']['Running']:
                        if time.monotonic() - started > 900:
                            raise RuntimeError('Research fixture exceeded fifteen minute budget')
                        time.sleep(10)
                        print(json.dumps({'mode': mode, 'round': iteration, 'elapsedSeconds': round(time.monotonic() - started, 1)}), flush=True)
                    logs = subprocess.run(['docker', 'logs', identifier], capture_output=True, timeout=15)
                    (arm / 'java.log').write_bytes(logs.stdout + logs.stderr)
                    state = owned(identifier, run_id)['State']
                    if state['ExitCode'] != 0 or state['OOMKilled']:
                        raise RuntimeError('Research fixture failed; inspect the bounded external java.log')
                    row = json.loads((arm / 'result.json').read_text(encoding='utf-8'))
                    row.update({'mode': mode, 'round': iteration, 'jvmOptions': options})
                    report['results'].append(row)
                    print(json.dumps({'mode': mode, 'round': iteration, 'cases': [{key: case[key] for key in ('case', 'medianMs', 'threadAllocatedBytesPerRequest', 'processCpuMsPerRequest', 'total')} for case in row['cases']]} ,ensure_ascii=False), flush=True)
                finally:
                    if identifier is not None:
                        if owned(identifier, run_id)['State']['Running']:
                            run(['docker', 'stop', '--time', '10', identifier])
                        run(['docker', 'rm', identifier])
                        if run(['docker', 'ps', '-aq', '--filter', 'label=com.gying.fixture.run=' + run_id]):
                            raise RuntimeError('Research fixture cleanup incomplete')
        if any(digest(path) != fingerprints[path.name] for path in sources) or digest(frozen) != report['inputSha256']:
            raise RuntimeError('Frozen workload or catalog changed during the experiment')
        if candidate is not None:
            report['acceptance'] = compare(report['results'])
        report['complete'] = True
    finally:
        current = inspect(identity['Id'])
        report['productionChanged'] = identity != ({key: current[key] for key in ('Id', 'Image')} | {'startedAt': current['State']['StartedAt']})
        (output / 'summary.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if report['productionChanged']:
        raise RuntimeError('Production identity changed during the isolated experiment')


if __name__ == '__main__':
    main()
