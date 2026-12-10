import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
import subprocess
import uuid

from service_activity_check import KIND, LABEL, RUN_LABEL, SERVICES, docker, identity, validate_fixture


def compare(baseline, candidate, expected_cases=4):
    if len(baseline['rows']) != expected_cases or len(candidate['rows']) != expected_cases:
        raise ValueError('All requested activity cases must finish exactly once')
    checks = []
    for old, new in zip(baseline['rows'], candidate['rows']):
        if old['case'] != new['case'] or old['count'] != new['count']:
            raise ValueError('Paired activity workloads differ')
        checks.append({'case': old['case'], 'digestEqual': old['digest'] == new['digest'],
                       'baselineCpuSeconds': old['cpuSeconds'], 'candidateCpuSeconds': new['cpuSeconds'],
                       'cpuRatio': new['cpuSeconds'] / old['cpuSeconds'] if old['cpuSeconds'] else None,
                       'cpuPassed': old['cpuSeconds'] >= .1 and new['cpuSeconds'] <= old['cpuSeconds'] * 1.05,
                       'p95DeltaMillis': new['p95Millis'] - old['p95Millis'],
                       'p95Passed': new['p95Millis'] - old['p95Millis'] <= max(2, old['p95Millis'] * .05),
                       'rssRatio': new['memory']['VmRSS'] / old['memory']['VmRSS'],
                       'rssPassed': new['memory']['VmRSS'] <= old['memory']['VmRSS'] * 1.05,
                       'peakRatio': new['memory']['VmHWM'] / old['memory']['VmHWM'],
                       'peakPassed': new['memory']['VmHWM'] <= old['memory']['VmHWM'] * 1.05})
    if len(checks) != expected_cases:
        raise ValueError('All requested activity cases must finish')
    return {'checks': checks, 'passed': all(all(row[name] for name in ('digestEqual', 'cpuPassed', 'p95Passed', 'rssPassed', 'peakPassed')) for row in checks)}


def main():
    parser = argparse.ArgumentParser(description='Frozen AB/BA/AB service activity overhead comparison without production credentials or network')
    parser.add_argument('--candidate', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--run', action='store_true')
    parser.add_argument('--role', choices=sorted(SERVICES), action='append')
    parser.add_argument('--case', choices=('all', 'health'), default='all')
    parser.add_argument('--requests', type=int, default=2000)
    parser.add_argument('--cpu-diagnostic', action='store_true')
    args = parser.parse_args()
    roles = args.role or list(SERVICES)
    if len(set(roles)) != len(roles):
        raise ValueError('Select each service at most once')
    if args.cpu_diagnostic and roles != ['publisher']:
        raise ValueError('CPU diagnostic is restricted to one publisher pair')
    if args.requests < 200 or args.requests > 10000:
        raise ValueError('--requests must stay within the bounded profiling range')
    case_count = 4 if args.case == 'all' else 1
    candidate = json.loads(args.candidate.read_text(encoding='utf-8'))
    production = {role: identity(name) for role, name in SERVICES.items()}
    if production != candidate['base'] or candidate['productionChanged'] or any(role not in candidate['images'] for role in roles):
        raise ValueError('Candidate no longer matches current production identities or is incomplete')
    root = Path(subprocess.check_output(['git', 'rev-parse', '--show-toplevel'], text=True).strip())
    pairs = 1 if args.cpu_diagnostic else 3
    protocol = {'production': production, 'candidateImages': candidate['images'],
                'roles': roles, 'caseMode': args.case, 'pairs': pairs, 'order': ['AB'] if args.cpu_diagnostic else ['AB', 'BA', 'AB'],
                'cpuDiagnostic': args.cpu_diagnostic, 'casesPerArm': case_count, 'requestsPerCase': args.requests,
                'warmupPerCase': 200, 'concurrency': 4, 'connections': 'close', 'cpus': 1, 'memoryBytes': 256 * 1024 ** 2,
                'network': 'none', 'productionMounts': [], 'hostPorts': [],
                'gates': {'responses': 'exact digest by case', 'cpu': 'service CPU at least .1s and candidate <= baseline * 1.05',
                          'p95': 'increase <= max(2ms, baseline * .05)', 'rssAndProcessPeak': 'candidate <= baseline * 1.05'},
                'limitations': ['Fixed local synthetic reads and rejects only; no production throughput or duty-cycle claim',
                                'Child service CPU excludes observer; entire fixture shares one CPU/256MiB and includes observer overhead',
                                'No real database, login, publication, credentials or persisted state; lifecycle gates remain separate'],
                'productionReady': False}
    print(json.dumps(protocol, ensure_ascii=False, indent=2), flush=True)
    if not args.run:
        return 0
    output = args.output.resolve()
    if output.exists():
        raise ValueError('Refusing to replace earlier profiling evidence')
    stage = output / 'worker'
    stage.mkdir(parents=True)
    for name in ['service_activity_worker.py', 'service_activity_worker.mjs']:
        content = (root / 'tools/benchmarks' / name).read_bytes()
        (stage / name).write_bytes(content)
        protocol.setdefault('workerSha256', {})[name] = hashlib.sha256(content).hexdigest()
    (output / 'protocol.json').write_text(json.dumps(protocol, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    result = {'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'runs': [], 'pairs': [], 'cleanup': [],
              'productionChanged': None, 'productionReady': False}
    try:
        for pair in range(1, pairs + 1):
            for role in roles:
                reports = {}
                for arm in (['baseline', 'candidate'] if pair != 2 else ['candidate', 'baseline']):
                    run_id = uuid.uuid4().hex[:12]
                    image = production[role]['image'] if arm == 'baseline' else candidate['images'][role]['id']
                    command = ['create', '--pull', 'never', '--network', 'none', '--read-only', '--cap-drop', 'ALL',
                               '--security-opt', 'no-new-privileges', '--memory', '256m', '--cpus', '1', '--pids-limit', '128',
                               '--label', LABEL + '=' + KIND, '--label', RUN_LABEL + '=' + run_id,
                               '--tmpfs', '/tmp:rw,noexec,nosuid,size=32m,mode=1777',
                               '--mount', 'type=bind,source=' + str(stage) + ',target=/fixture-source,readonly',
                               '--env', 'GYING_ACTIVITY_ENABLED=' + str(arm == 'candidate').lower(),
                               '--env', 'SOCIAL_ACTIVITY_ENABLED=' + str(arm == 'candidate').lower(),
                               '--env', 'ACTIVITY_PROFILE_CASES=' + args.case,
                               '--env', 'ACTIVITY_PROFILE_COUNT=' + str(args.requests),
                               '--env', 'ACTIVITY_CPU_DIAGNOSTIC=' + str(args.cpu_diagnostic).lower(),
                               '--env', 'PYTHONDONTWRITEBYTECODE=1', '--entrypoint', 'python' if role == 'source' else 'node', image,
                               '/fixture-source/service_activity_worker.' + ('py' if role == 'source' else 'mjs')]
                    identifier = docker(command).decode().strip()
                    try:
                        validate_fixture(json.loads(docker(['inspect', identifier]))[0], identifier, run_id, stage)
                        docker(['start', identifier])
                        exit_code = int(docker(['wait', identifier], timeout=180).decode().strip())
                        facts = validate_fixture(json.loads(docker(['inspect', identifier]))[0], identifier, run_id, stage)
                        log = subprocess.run(['docker', 'logs', identifier], capture_output=True, timeout=15)
                        name = f'pair-{pair}-{role}-{arm}'
                        (output / (name + '-stderr.log')).write_bytes(log.stderr)
                        if exit_code or facts['State']['OOMKilled'] or log.returncode:
                            (output / (name + '-stdout.log')).write_bytes(log.stdout)
                            raise RuntimeError('Isolated service activity worker failed; inspect fixture logs')
                        report = json.loads(log.stdout)
                        if args.cpu_diagnostic:
                            profile = json.dumps(report.pop('cpuProfile')).encode('utf-8')
                            if len(profile) > 8 * 1024 ** 2:
                                raise RuntimeError('CPU profile exceeds the frozen evidence budget')
                            json.loads(profile)
                            (output / (name + '.cpuprofile')).write_bytes(profile)
                        (output / (name + '.json')).write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
                        reports[arm] = report
                        result['runs'].append({'pair': pair, 'role': role, 'arm': arm, 'image': image,
                                               'exit': exit_code, 'oom': facts['State']['OOMKilled'], 'report': name + '.json'})
                        print(json.dumps({'pair': pair, 'role': role, 'arm': arm, 'completed': True}), flush=True)
                    finally:
                        facts = validate_fixture(json.loads(docker(['inspect', identifier]))[0], identifier, run_id, stage)
                        if facts['State']['Running']:
                            docker(['stop', '--time', '15', identifier])
                        docker(['rm', identifier])
                        absent = not docker(['ps', '-aq', '--no-trunc', '--filter', 'id=' + identifier]).strip()
                        result['cleanup'].append({'id': identifier, 'removed': absent})
                        if not absent:
                            raise RuntimeError('Owned profile fixture remains')
                reviewed = compare(reports['baseline'], reports['candidate'], case_count)
                result['pairs'].append({'pair': pair, 'role': role, **reviewed})
        result['completed'] = True
        result['cpuDiagnostic'] = args.cpu_diagnostic
        result['screenPassed'] = not args.cpu_diagnostic and all(pair['passed'] for pair in result['pairs'])
    finally:
        result['productionChanged'] = {role: identity(name) for role, name in SERVICES.items()} != production
        result['completedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        (output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if result['productionChanged']:
        raise RuntimeError('Production identity changed during overhead screening')
    print(json.dumps({'result': str(output / 'result.json'), 'screenPassed': result.get('screenPassed'),
                      'productionChanged': result['productionChanged'], 'productionReady': False}, ensure_ascii=False))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
