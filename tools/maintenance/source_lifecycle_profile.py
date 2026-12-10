"""Plan-first lifecycle screening without production credentials, network or service restarts."""

import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
import re
import time
import uuid

from service_activity_check import KIND, LABEL, RUN_LABEL, SERVICES, docker, identity, validate_fixture


TASK_LABEL = 'com.gying.fixture.task'
TASK = 'source-lifecycle-v1'


def validate_owned(facts, identifier, run_id, stage, image):
    validate_fixture(facts, identifier, run_id, stage)
    settings = facts['HostConfig']
    if (facts.get('Image') != image or facts['Config']['Labels'].get(TASK_LABEL) != TASK
            or settings.get('CapDrop') != ['ALL'] or settings.get('PidsLimit') != 128
            or not any(item.startswith('no-new-privileges') for item in settings.get('SecurityOpt') or [])):
        raise ValueError('Only the cap-dropped owned lifecycle fixture may be controlled')
    return facts


def review(report, source_sha):
    expected = {'schema', 'protocolComplete', 'sourceSha256', 'pythonVersion', 'rows', 'runtimeAccountApplied',
                'runtimeAccountSurvivesRestart', 'drain', 'productionReady', 'limitations'}
    if (set(report) != expected or report['schema'] != 1 or report['protocolComplete'] is not True
            or report['sourceSha256'] != source_sha or report['productionReady'] is not False
            or report['runtimeAccountApplied'] is not True or type(report['runtimeAccountSurvivesRestart']) is not bool
            or len(report['rows']) != 3):
        raise ValueError('Lifecycle protocol, source binding or required evidence is incomplete')
    digests = []
    authentication_counts = []
    for number, row in enumerate(report['rows'], 1):
        fields = {'generation', 'concurrency', 'readyMillis', 'cold', 'warm', 'coldUpstream', 'warmUpstream',
                  'memoryReady', 'memoryAfterBusiness'}
        if (set(row) != fields or row['generation'] != number or row['concurrency'] != (2 if number == 2 else 1)
                or len(row['cold']) != row['concurrency'] or type(row['readyMillis']) not in (int, float)
                or not 0 <= row['readyMillis'] <= 12000):
            raise ValueError('All three frozen source generations must complete')
        for timing in [*row['cold'], row['warm']]:
            if (set(timing) != {'millis', 'digest'} or type(timing.get('millis')) not in (int, float) or not 0 <= timing['millis'] <= 20000
                    or not re.fullmatch('[0-9a-f]{64}', timing.get('digest', ''))):
                raise ValueError('Bounded successful business timing is required')
            digests.append(timing['digest'])
        for memory in (row['memoryReady'], row['memoryAfterBusiness']):
            if set(memory) != {'VmRSS', 'VmHWM'} or any(type(value) is not int or not 0 < value <= 2 ** 63 for value in memory.values()):
                raise ValueError('Source process memory evidence is missing or invalid')
        for counts in (row['coldUpstream'], row['warmUpstream']):
            if set(counts) != {'home', 'powGet', 'powPost', 'loginGet', 'loginPost'} or any(type(value) is not int or value < 0 for value in counts.values()):
                raise ValueError('Fixed nonnegative upstream counters are required')
        cold, warm = row['coldUpstream'], row['warmUpstream']
        if (cold['home'] < row['concurrency'] + 2 or warm['home'] != 1
                or any(cold[name] != 1 or warm[name] != 0 for name in ('powGet', 'powPost', 'loginGet', 'loginPost'))):
            raise ValueError('Cold single-flight and warm-session authentication work differ from the frozen case')
        authentication_counts.append(cold['powPost'] + cold['loginPost'])
    drain = report['drain']
    if (len(set(digests)) != 1 or drain.get('aliveWhileBusinessBlocked') is not True
            or drain.get('exitCode') != 0 or drain.get('businessDigest') != digests[0]):
        raise ValueError('Business identity or active-request draining did not pass')
    return {'diagnosisCompleted': True, 'businessResponsesEqual': True, 'concurrentAuthSingleFlight': True,
            'activeBusinessDrainPassed': True, 'runtimeAccountSurvivesRestart': report['runtimeAccountSurvivesRestart'],
            'coldAuthenticationActions': authentication_counts, 'directEnvRestartAdmitted': False,
            'reasons': ['Runtime account state is lost on restart' if not report['runtimeAccountSurvivesRestart'] else 'Runtime state alone does not cover the lifecycle contract',
                        'Cold processes repeat PoW/login that warm requests do not perform',
                        'Seven-day duty, persisted sessions, original caller budgets, writes/UNKNOWN and wake-up ownership remain gates'],
            'productionReady': False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--run', action='store_true')
    arguments = parser.parse_args()
    services = {**SERVICES, 'backend': 'gying-movie-backend-1'}
    production = {role: identity(name) for role, name in services.items()}
    source = production['source']
    facts = json.loads(docker(['inspect', source['id']]))[0]
    environment = dict(entry.split('=', 1) for entry in facts['Config'].get('Env') or [])
    if environment.get('GYING_REQUEST_INTERVAL_MS', '1000') != '1000' or environment.get('GYING_ACTIVITY_ENABLED', 'false').lower() != 'true':
        raise ValueError('The frozen source interval/activity settings no longer match production')
    source_sha = docker(['exec', source['id'], 'sha256sum', '/app/gying_crawler.py']).decode().split()[0]
    if not re.fullmatch('[0-9a-f]{64}', source_sha):
        raise ValueError('Deployed source code fingerprint is missing')
    image = json.loads(docker(['image', 'inspect', source['image']]))[0]
    if any(re.search('COOKIE|PASSWORD|SECRET|TOKEN|API_KEY', entry.split('=', 1)[0], re.I)
           and entry.split('=', 1)[-1] for entry in image['Config'].get('Env') or []):
        raise ValueError('Cached source image contains private environment values')
    worker = Path(__file__).resolve().parents[1] / 'benchmarks/source_lifecycle_worker.py'
    worker_content = worker.read_bytes()
    protocol = {'production': production, 'sourceSha256': source_sha,
                'workerSha256': hashlib.sha256(worker_content).hexdigest(),
                'toolSha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                'network': 'none', 'cpu': 1, 'memoryBytes': 256 * 1024 ** 2, 'tmpfsBytes': 32 * 1024 ** 2,
                'hostPorts': [], 'productionMounts': [], 'generations': 3, 'deadlineSeconds': 120,
                'requestIntervalMillis': 1000, 'activityEnabled': True, 'extraEvidenceBudgetBytes': 512 * 1024,
                'productionReady': False}
    print(json.dumps(protocol, indent=2), flush=True)
    if not arguments.run:
        return 0
    output = arguments.output.resolve()
    if output.exists():
        raise ValueError('Refusing to overwrite earlier lifecycle evidence')
    stage = output / 'worker'
    stage.mkdir(parents=True)
    (stage / worker.name).write_bytes(worker_content)
    (output / 'protocol.json').write_text(json.dumps(protocol, indent=2) + '\n', encoding='utf-8')
    result = {'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'completed': False,
              'productionChanged': None, 'productionReady': False}
    run_id = uuid.uuid4().hex[:12]
    identifier = None
    try:
        command = ['create', '--pull', 'never', '--network', 'none', '--read-only', '--cap-drop', 'ALL',
                   '--security-opt', 'no-new-privileges', '--memory', '256m', '--cpus', '1', '--pids-limit', '128',
                   '--label', LABEL + '=' + KIND, '--label', RUN_LABEL + '=' + run_id, '--label', TASK_LABEL + '=' + TASK,
                   '--tmpfs', '/tmp:rw,noexec,nosuid,size=32m,mode=1777',
                   '--mount', 'type=bind,source=' + str(stage) + ',target=/fixture-source,readonly',
                   '--env', 'PYTHONDONTWRITEBYTECODE=1', '--env', 'FIXTURE_SOURCE_SHA256=' + source_sha,
                   '--entrypoint', 'python', source['image'], '/fixture-source/' + worker.name]
        identifier = docker(command).decode().strip()
        def owned():
            return validate_owned(json.loads(docker(['inspect', identifier]))[0], identifier, run_id, stage, source['image'])
        owned()
        docker(['start', identifier])
        started = time.monotonic()
        while owned()['State']['Running']:
            if time.monotonic() - started > protocol['deadlineSeconds']:
                raise TimeoutError('Owned lifecycle fixture exceeded its frozen two-minute budget')
            time.sleep(2)
        facts = owned()
        raw = docker(['logs', '--tail', '4', identifier])
        if len(raw) > 131072:
            raise ValueError('Lifecycle receipt exceeded its byte budget')
        report = json.loads(raw)
        if facts['State']['ExitCode'] or facts['State']['OOMKilled']:
            result['workerFailure'] = {'failureType': report.get('failureType'), 'exit': facts['State']['ExitCode'],
                                       'oom': facts['State']['OOMKilled']}
            raise RuntimeError('Owned lifecycle worker failed')
        result['review'] = review(report, source_sha)
        (output / 'worker-result.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
        result['completed'] = True
    finally:
        if identifier is not None:
            facts = validate_owned(json.loads(docker(['inspect', identifier]))[0], identifier, run_id, stage, source['image'])
            if facts['State']['Running']:
                docker(['stop', '--time', '5', identifier])
            docker(['rm', identifier])
            result['cleanup'] = {'id': identifier,
                                 'removed': not docker(['ps', '-aq', '--no-trunc', '--filter', 'id=' + identifier]).strip()}
        result['productionChanged'] = {role: identity(name) for role, name in services.items()} != production
        result['finishedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        (output / 'result.json').write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
        print(json.dumps(result, indent=2), flush=True)
    if result['productionChanged'] or not result['completed'] or not result['cleanup']['removed']:
        raise RuntimeError('Lifecycle diagnosis did not complete its identity and cleanup gates')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
