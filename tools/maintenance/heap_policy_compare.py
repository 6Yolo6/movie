"""Screen bounded heap policies offline on the current backend image without changing production."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import statistics
import subprocess
import time
import uuid


KIND = 'catalog-heap-policy'


def policy_options(mode, policy, interval_ms):
    if mode not in ('baseline', 'candidate') or policy not in ('free-ratio', 'concurrent-periodic', 'combined') or not 1000 <= interval_ms <= 60000:
        raise ValueError('Unsupported or unbounded heap comparison policy')
    options = ['-Xms128m', '-Xmx512m', '-XX:MaxMetaspaceSize=160m', '-XX:ReservedCodeCacheSize=96m', '-Xss512k',
               '-XX:ActiveProcessorCount=4', '-XX:+UseG1GC', '-XX:MaxGCPauseMillis=200',
               '-XX:G1PeriodicGCInterval=' + str(interval_ms), '-XX:+UseStringDeduplication', '-XX:+ExitOnOutOfMemoryError']
    concurrent = mode == 'candidate' and policy in ('concurrent-periodic', 'combined')
    options.append('-XX:' + ('+' if concurrent else '-') + 'G1PeriodicGCInvokesConcurrent')
    if mode == 'candidate' and policy in ('free-ratio', 'combined'):
        options += ['-XX:MinHeapFreeRatio=10', '-XX:MaxHeapFreeRatio=30']
    return options


def acceptance(metrics):
    old, new = metrics['baseline'], metrics['candidate']
    required = ('activeWorkloadMedianMs', 'activeCpuMedianMsPerRound', 'idleCgroupMemoryMedianAfterPressure')
    if any(not isinstance(values.get(key), (int, float)) or not math.isfinite(values[key]) or values[key] <= 0
           for values in (old, new) for key in required):
        raise ValueError('Heap screening requires finite positive timing and memory metrics')
    baseline = old['activeWorkloadMedianMs']
    candidate = new['activeWorkloadMedianMs']
    threshold = max(2, baseline * 0.05)
    cpu_ratio = new['activeCpuMedianMsPerRound'] / old['activeCpuMedianMsPerRound']
    memory_ratio = new['idleCgroupMemoryMedianAfterPressure'] / old['idleCgroupMemoryMedianAfterPressure']
    latency_passed = candidate <= baseline + threshold
    cpu_passed = cpu_ratio <= 1.05
    memory_passed = memory_ratio <= 1.05
    return {'latencyMedianRegressionMs': candidate - baseline, 'allowedRegressionMs': threshold,
            'latencyGatePassed': latency_passed, 'activeCpuRatio': cpu_ratio, 'activeCpuGatePassed': cpu_passed,
            'searchOnlyIdleMemoryRatio': memory_ratio, 'searchOnlyIdleMemoryGatePassed': memory_passed,
            'performanceGatePassed': latency_passed and cpu_passed and memory_passed,
            'benefitObserved': memory_ratio <= 0.8 or cpu_ratio <= 0.9,
            'searchOnlyIdleMemoryReductionBytes': old['idleCgroupMemoryMedianAfterPressure'] - new['idleCgroupMemoryMedianAfterPressure'],
            'productionReady': False}


def timed_metrics(row):
    before, after = row['beforeActiveWorkload'], row['afterActiveWorkload']
    count = len(row['activeWorkload'])
    if not count:
        raise ValueError('Timed workload is absent')
    keys = ('processCpuNanos', 'gcCount', 'gcMillis', 'compilationMillis')
    if any(after[key] < before[key] for key in keys):
        raise ValueError('Timed workload counters moved backwards')
    return {'cpuMsPerRound': (after['processCpuNanos'] - before['processCpuNanos']) / 1_000_000 / count,
            'gcCount': after['gcCount'] - before['gcCount'], 'gcMillis': after['gcMillis'] - before['gcMillis'],
            'compilationMillis': after['compilationMillis'] - before['compilationMillis']}


def paired_acceptance(rows):
    grouped = {}
    for row in rows:
        if row['mode'] not in ('baseline', 'candidate') or not isinstance(row['round'], int) or not 1 <= row['round'] <= 3:
            raise ValueError('Unknown comparison mode or round')
        pair = grouped.setdefault(row['round'], {})
        if row['mode'] in pair:
            raise ValueError('Duplicate comparison arm in a round')
        pair[row['mode']] = row
    pairs = []
    for iteration, pair in sorted(grouped.items()):
        if set(pair) != {'baseline', 'candidate'}:
            raise ValueError('Comparison round is not paired')
        metrics = {}
        for mode, row in pair.items():
            times = [point['millis'] for point in row['activeWorkload']]
            if not times or any(not math.isfinite(value) or value <= 0 for value in times):
                raise ValueError('Paired timings are invalid')
            metrics[mode] = {'activeWorkloadMedianMs': statistics.median(times),
                             'activeCpuMedianMsPerRound': timed_metrics(row)['cpuMsPerRound'],
                             'idleCgroupMemoryMedianAfterPressure': row['idleAfterPressure'][-1]['cgroupMemoryBytes']}
        pairs.append({'round': iteration, 'baseline': metrics['baseline'], 'candidate': metrics['candidate'],
                      'acceptance': acceptance(metrics)})
    latency = sum(not pair['acceptance']['latencyGatePassed'] for pair in pairs)
    cpu = sum(not pair['acceptance']['activeCpuGatePassed'] for pair in pairs)
    memory = sum(not pair['acceptance']['searchOnlyIdleMemoryGatePassed'] for pair in pairs)
    return {'pairs': pairs, 'pairCount': len(pairs), 'minimumPairs': 3,
            'latencyRegressingPairs': latency, 'cpuRegressingPairs': cpu, 'idleMemoryRegressingPairs': memory,
            'rejectionConfirmed': max(latency, cpu, memory) >= 2,
            'performanceGatePassed': len(pairs) == 3 and max(latency, cpu, memory) == 0,
            'productionReady': False}


def run(arguments, timeout=120):
    result = subprocess.run(arguments, capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError('Heap policy command failed: ' + arguments[0] + '; ' + result.stderr.decode('utf-8', errors='replace')[-1500:])
    return result.stdout.decode('utf-8').strip()


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def inspect(identifier):
    return json.loads(run(['docker', 'inspect', identifier]))[0]


def owned(identifier, run_id):
    facts = inspect(identifier)
    if facts['Id'] != identifier or facts['Config']['Labels'].get('com.gying.fixture') != KIND or facts['Config']['Labels'].get('com.gying.fixture.run') != run_id:
        raise RuntimeError('Heap policy fixture ownership differs')
    return facts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--runtime', type=Path, required=True)
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--repeats', type=int, default=3)
    parser.add_argument('--gc-policy', choices=('free-ratio', 'concurrent-periodic', 'combined'), default='free-ratio')
    parser.add_argument('--interval-ms', type=int, default=5000)
    parser.add_argument('--warmup-rounds', type=int, default=15)
    arguments = parser.parse_args()
    if not 1 <= arguments.repeats <= 3 or not 1000 <= arguments.interval_ms <= 60000 or not 1 <= arguments.warmup_rounds <= 30:
        parser.error('Use 1–3 pairs, bounded interval and 1–30 warmup rounds')
    repo = Path(run(['git', 'rev-parse', '--show-toplevel'])).resolve()
    frozen = arguments.input.resolve(strict=True)
    runtime = arguments.runtime.resolve(strict=True)
    skinny = runtime / 'movie-backend-0.0.1-SNAPSHOT.jar'
    libraries = runtime / 'lib'
    if frozen.stat().st_size > 128 * 1024 * 1024 or not list(libraries.glob('spring-jdbc-*.jar')):
        raise ValueError('Use the bounded public catalog and existing runtime libraries')
    source = inspect('gying-movie-backend-1')
    expected = run(['docker', 'exec', source['Id'], 'sha256sum', '/app/' + skinny.name]).split()[0]
    if digest(skinny) != expected:
        raise ValueError('Host application JAR differs from the running backend')
    output = arguments.output.resolve()
    if output.exists() or output == repo or output.is_relative_to(repo):
        raise ValueError('Choose a new evidence directory outside the workspace')
    output.mkdir(parents=True)
    classes = output / 'classes'
    sources = [repo / 'tools/benchmarks/CatalogHeapPolicyProfile.java']
    for path in sources:
        shutil.copyfile(path, output / path.name)
    fingerprint_sources = [*sources, Path(__file__).resolve()]
    shutil.copyfile(Path(__file__), output / Path(__file__).name)
    fingerprints = {path.name: digest(path) for path in fingerprint_sources}
    java = arguments.java.resolve(strict=True)
    javac = java.with_name('javac.exe' if os.name == 'nt' else 'javac')
    run([str(javac), '-encoding', 'UTF-8', '-cp', os.pathsep.join([str(skinny), str(libraries / '*')]), '-d', str(classes), *map(str, sources)])
    report = {'image': source['Image'], 'sourceCommit': run(['git', 'rev-parse', 'HEAD']), 'sourceFingerprints': fingerprints,
              'skinnyJarSha256': expected, 'frozenInputSha256': digest(frozen), 'gcPolicy': arguments.gc_policy, 'productionChanged': False,
              'productionReady': False,
              'intervalMillis': arguments.interval_ms, 'warmupRounds': arguments.warmup_rounds, 'complete': False,
              'limits': {'cpu': 2, 'memoryBytes': 1024 ** 3, 'heapMaxBytes': 512 * 1024 ** 2}, 'results': [],
              'limitations': ['Offline catalog services on the production JRE; no database, HTTP stack, tasks or private state',
                              '192 MiB transient allocation is a bounded stress fixture, not a production allocation measurement',
                              'Periodic interval is ' + str(arguments.interval_ms) + 'ms in both arms versus 60000ms in production; no explicit GC requested',
                              'Idle memory samples include search only, frozen fixture input and its JDBC adapter; not the full backend live set',
                              'Fixed warmup count does not prove JIT convergence; timed compilation is reported separately',
                              'Small fixed workload is not production P95 or capacity; passing this screen never authorizes production tuning']}
    try:
        for iteration in range(arguments.repeats):
            modes = ('baseline', 'candidate') if iteration % 2 == 0 else ('candidate', 'baseline')
            for mode in modes:
                run_id = uuid.uuid4().hex[:12]
                identifier = None
                destination = output / (mode + '-' + str(iteration + 1))
                destination.mkdir()
                options = policy_options(mode, arguments.gc_policy, arguments.interval_ms)
                try:
                    identifier = run(['docker', 'create', '--pull', 'never', '--network', 'none', '--read-only',
                                      '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges', '--user', '10001:10001',
                                      '--memory', '1g', '--cpus', '2', '--pids-limit', '128',
                                      '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id,
                                      '--tmpfs', '/tmp:rw,nosuid,size=32m,mode=1777',
                                      '--mount', 'type=bind,source=' + str(classes) + ',target=/probe,readonly',
                                      '--mount', 'type=bind,source=' + str(frozen) + ',target=/input.json,readonly',
                                      '--mount', 'type=bind,source=' + str(destination) + ',target=/results',
                                      '--entrypoint', 'java', source['Image'], *options,
                                      '-Xlog:gc:file=/results/gc.log:time,uptimemillis,level,tags:filecount=1,filesize=4m',
                                      '-cp', '/probe:/app/' + skinny.name + ':/app/lib/*',
                                      'com.gying.movie.service.impl.CatalogHeapPolicyProfile', '/input.json', '/results/result.json', str(arguments.warmup_rounds), str(arguments.interval_ms + 1000)])
                    owned(identifier, run_id)
                    run(['docker', 'start', identifier])
                    started = time.monotonic()
                    while owned(identifier, run_id)['State']['Running']:
                        if time.monotonic() - started > 300:
                            raise RuntimeError('Heap policy fixture exceeded five minute budget')
                        time.sleep(5)
                        print(json.dumps({'mode': mode, 'round': iteration + 1, 'elapsedSeconds': round(time.monotonic() - started, 1)}), flush=True)
                    logs = subprocess.run(['docker', 'logs', identifier], capture_output=True, timeout=15)
                    (destination / 'java.log').write_bytes(logs.stdout + logs.stderr)
                    facts = owned(identifier, run_id)
                    if facts['State']['ExitCode'] != 0 or facts['State']['OOMKilled']:
                        raise RuntimeError('Heap fixture failed; see bounded local java.log')
                    data = json.loads((destination / 'result.json').read_text())
                    data.update({'mode': mode, 'round': iteration + 1, 'jvmOptions': options})
                    report['results'].append(data)
                    print(json.dumps({'mode': mode, 'idle': data['idleAfterPressure'][-1], 'digest': data['digest']}), flush=True)
                finally:
                    if identifier is not None:
                        facts = owned(identifier, run_id)
                        if facts['State']['Running']:
                            run(['docker', 'stop', '--time', '5', identifier])
                        run(['docker', 'rm', identifier])
        report['allDigestsEqual'] = len({row['digest'] for row in report['results']}) == 1
        report['metrics'] = {}
        for mode in ('baseline', 'candidate'):
            rows = [row for row in report['results'] if row['mode'] == mode]
            deltas = [timed_metrics(row) for row in rows]
            report['metrics'][mode] = {
                'idleHeapCommittedMedianAfterPressure': statistics.median(row['idleAfterPressure'][-1]['heapCommittedBytes'] for row in rows),
                'idleCgroupMemoryMedianAfterPressure': statistics.median(row['idleAfterPressure'][-1]['cgroupMemoryBytes'] for row in rows),
                'heapCommittedMedianBeforeTimedWorkload': statistics.median(row['beforeActiveWorkload']['heapCommittedBytes'] for row in rows),
                'cgroupMemoryMedianBeforeTimedWorkload': statistics.median(row['beforeActiveWorkload']['cgroupMemoryBytes'] for row in rows),
                'activeWorkloadMedianMs': statistics.median(point['millis'] for row in rows for point in row['activeWorkload']),
                'activeCpuMedianMsPerRound': statistics.median(delta['cpuMsPerRound'] for delta in deltas),
                'timedGcCountMedian': statistics.median(delta['gcCount'] for delta in deltas),
                'timedGcMillisMedian': statistics.median(delta['gcMillis'] for delta in deltas),
                'timedCompilationMillisMedian': statistics.median(delta['compilationMillis'] for delta in deltas)}
        report['correctnessPassed'] = report['allDigestsEqual'] and all(row['searchDigestMatches'] and row['documentsTotal'] == row['rows'] for row in report['results'])
        report['acceptance'] = acceptance(report['metrics'])
        report['pairedAcceptance'] = paired_acceptance(report['results'])
        report['offlineScreenPassed'] = (report['correctnessPassed'] and report['acceptance']['performanceGatePassed']
                                         and report['pairedAcceptance']['performanceGatePassed'] and report['acceptance']['benefitObserved'])
        if digest(frozen) != report['frozenInputSha256'] or any(digest(path) != fingerprints[path.name] for path in fingerprint_sources):
            raise RuntimeError('Frozen input or benchmark changed during comparison')
        current = inspect('gying-movie-backend-1')
        if current['Id'] != source['Id'] or current['Image'] != source['Image'] or current['State']['StartedAt'] != source['State']['StartedAt']:
            raise RuntimeError('Production runtime changed during comparison')
        report['complete'] = True
    finally:
        (output / 'summary.json').write_text(json.dumps(report, indent=2) + '\n')
    if not report.get('complete') or not report.get('correctnessPassed'):
        raise RuntimeError('Heap policy correctness gate failed')


if __name__ == '__main__':
    main()
