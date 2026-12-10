import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
import subprocess

from service_activity_check import docker, identity


SOURCE = 'gying-movie-gying-source-1'
UNCHANGED = ['gying-movie-backend-1', 'gying-movie-social-publisher-1', 'gying-movie-frontend-1']
IDLE_CHECK = '''import http.client,json,os,pathlib
connection=http.client.HTTPConnection('127.0.0.1',8091,timeout=5)
connection.request('GET','/account',headers={'X-Internal-Token':os.getenv('GYING_SOURCE_API_TOKEN',''),'Connection':'close'})
response=connection.getresponse();account=json.loads(response.read(8192));connection.close()
status=dict(line.split(':',1) for line in pathlib.Path('/proc/1/status').read_text().splitlines() if ':' in line)
established=sum(1 for name in ['tcp','tcp6'] for line in pathlib.Path('/proc/net/'+name).read_text().splitlines()[1:]
                if line.split()[1].split(':')[-1]=='1F9B' and line.split()[3]=='01')
print(json.dumps({'http':response.status,'source':account.get('source'),'threads':int(status['Threads']),
                 'established':established,'usernameMatchesEnvironment':account.get('username')==os.getenv('GYING_USERNAME',''),
                 'targetMatchesEnvironment':account.get('targetUser')==os.getenv('GYING_TARGET_USER','救星小窝')}))
'''


def config_fingerprint(facts):
    config = facts['Config']
    host = facts['HostConfig']
    environment = sorted(entry for entry in config.get('Env', []) if not entry.startswith('GYING_ACTIVITY_ENABLED='))
    selected = {'environment': environment, 'user': config['User'], 'entrypoint': config.get('Entrypoint'), 'cmd': config['Cmd'],
                'workingDirectory': config['WorkingDir'], 'mounts': facts.get('Mounts'),
                'networks': sorted(facts['NetworkSettings']['Networks']),
                'host': {name: host.get(name) for name in ['Memory', 'MemorySwap', 'NanoCpus', 'PidsLimit', 'Privileged',
                    'ReadonlyRootfs', 'CapDrop', 'SecurityOpt', 'PortBindings', 'RestartPolicy', 'Tmpfs', 'LogConfig', 'ExtraHosts']}}
    return hashlib.sha256(json.dumps(selected, sort_keys=True).encode()).hexdigest()


def validate_screen(candidate, screen, protocol):
    if not screen.get('completed') or screen.get('productionChanged') or protocol['candidateImages'] != candidate['images']:
        raise ValueError('Screen evidence is incomplete or belongs to another candidate')
    pairs = [pair for pair in screen['pairs'] if pair['role'] == 'source']
    if ([pair['pair'] for pair in pairs] != [1, 2, 3]
            or not all(pair['passed'] and len(pair['checks']) == 4 for pair in pairs)
            or not all(row[name] for pair in pairs for row in pair['checks']
                       for name in ('digestEqual', 'cpuPassed', 'p95Passed', 'rssPassed', 'peakPassed'))):
        raise ValueError('Source must independently pass all three pairs and four cases')


def compose(files, service_image, enabled):
    command = ['compose', '-p', 'gying-movie']
    for path in files:
        command += ['-f', str(path)]
    command += ['up', '-d', '--no-deps', '--no-build', '--pull', 'never', '--timeout', '35', 'gying-source']
    docker(command, timeout=120)
    facts = json.loads(docker(['inspect', SOURCE]))[0]
    environment = dict(entry.split('=', 1) for entry in facts['Config'].get('Env', []))
    if facts['Image'] != service_image or environment.get('GYING_ACTIVITY_ENABLED', 'false') != enabled:
        raise RuntimeError('Source image or activity toggle does not match the selected release')
    return facts


def main():
    parser = argparse.ArgumentParser(description='Source-only lightweight activity delivery; publisher and lifecycle policy stay unchanged')
    parser.add_argument('--candidate', type=Path)
    parser.add_argument('--screen', type=Path)
    parser.add_argument('--regression', type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--deploy', action='store_true')
    parser.add_argument('--rollback', action='store_true')
    args = parser.parse_args()
    output = args.output.resolve()
    if args.rollback and args.deploy:
        parser.error('--rollback and --deploy are mutually exclusive')
    if args.rollback:
        plan = json.loads((output / 'plan.json').read_text(encoding='utf-8'))
        if identity(SOURCE)['image'] != plan['newImage']:
            raise ValueError('Rollback is only valid for this deployed source image')
        guard = json.loads(docker(['exec', SOURCE, 'python', '-c', IDLE_CHECK]))
        if (guard['http'] != 200 or guard['source'] != 'ENV' or guard['threads'] > 2 or guard['established']
                or not guard['usernameMatchesEnvironment'] or not guard['targetMatchesEnvironment']):
            raise ValueError('Source is active or has runtime-only account configuration; stop rollback')
        restored = compose([*plan['composeFiles'], output / 'rollback.json'], plan['oldImage'], 'false')
        print(json.dumps({'rolledBack': True, 'image': restored['Image']}))
        return 0
    if not all((args.candidate, args.screen, args.regression)):
        parser.error('--candidate, --screen and --regression are required except for --rollback')
    candidate = json.loads(args.candidate.read_text(encoding='utf-8'))
    screen = json.loads(args.screen.read_text(encoding='utf-8'))
    protocol = json.loads((args.screen.parent / 'protocol.json').read_text(encoding='utf-8'))
    validate_screen(candidate, screen, protocol)
    regression = json.loads(args.regression.read_text(encoding='utf-8'))
    regression_protocol = json.loads((args.regression.parent / 'protocol.json').read_text(encoding='utf-8'))
    source_run = [row for row in regression['runs'] if row['role'] == 'source']
    if (not source_run or source_run[0]['exit'] or source_run[0]['oom'] or regression['productionChanged']
            or any(regression_protocol['sourceManifest'][name] != candidate['files'][name]
                   for name in ['crawler/gying_crawler.py', 'crawler/service_activity.py'])):
        raise ValueError('Exact production source overlay has not passed regression')
    if identity(SOURCE) != candidate['base']['source']:
        raise ValueError('Live source changed after screening')
    facts = json.loads(docker(['inspect', SOURCE]))[0]
    files = facts['Config']['Labels']['com.docker.compose.project.config_files'].split(',')
    if not any(Path(name).name == 'docker-compose.prod.yml' for name in files) or not all(Path(name).is_file() for name in files):
        raise ValueError('Existing production Compose chain is incomplete')
    guard = json.loads(docker(['exec', facts['Id'], 'python', '-c', IDLE_CHECK]))
    if (guard['http'] != 200 or guard['source'] != 'ENV' or guard['threads'] != 1 or guard['established']
            or not guard['usernameMatchesEnvironment'] or not guard['targetMatchesEnvironment']):
        raise ValueError('Source has work in flight or runtime-only account configuration; do not restart')
    unchanged = {name: identity(name) for name in UNCHANGED}
    plan = {'createdAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'old': candidate['base']['source'],
            'oldImage': facts['Image'], 'newImage': candidate['images']['source']['id'], 'composeFiles': files,
            'configFingerprint': config_fingerprint(facts), 'unchanged': unchanged, 'idleGuard': guard,
            'scope': 'source activity aggregates only; keep service resident, no SQL, credentials or storage migration'}
    print(json.dumps(plan, ensure_ascii=False, indent=2), flush=True)
    if not args.deploy:
        return 0
    if output.exists():
        raise ValueError('Refusing to overwrite a prior release record')
    output.mkdir(parents=True)
    (output / 'plan.json').write_text(json.dumps(plan, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    for name, image, enabled in [('candidate', plan['newImage'], 'true'), ('rollback', plan['oldImage'], 'false')]:
        overlay = {'services': {'gying-source': {'image': image, 'environment': {'GYING_ACTIVITY_ENABLED': enabled}}}}
        (output / (name + '.json')).write_text(json.dumps(overlay, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    docker(['image', 'tag', plan['oldImage'], 'gying-source:rollback-activity-20261210'])
    result = {'deployed': False, 'rolledBack': False}
    try:
        deployed = compose([*files, output / 'candidate.json'], plan['newImage'], 'true')
        if config_fingerprint(deployed) != plan['configFingerprint']:
            raise RuntimeError('Source runtime configuration changed outside the allowed activity toggle')
        if {name: identity(name) for name in UNCHANGED} != unchanged:
            raise RuntimeError('An unrelated service identity changed')
        result.update(deployed=True, container=deployed['Id'], image=deployed['Image'], startedAt=deployed['State']['StartedAt'])
    except Exception:
        current = json.loads(docker(['inspect', SOURCE]))[0]
        if current['Image'] == plan['newImage']:
            compose([*files, output / 'rollback.json'], plan['oldImage'], 'false')
            result['rolledBack'] = True
        raise
    finally:
        (output / 'deployment.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
