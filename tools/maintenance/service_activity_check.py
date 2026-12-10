import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
import re
import subprocess
import uuid


KIND = 'service-activity-check'
LABEL = 'com.gying.fixture'
RUN_LABEL = 'com.gying.fixture.run'
SERVICES = {'source': 'gying-movie-gying-source-1', 'publisher': 'gying-movie-social-publisher-1'}


def docker(arguments, timeout=30):
    result = subprocess.run(['docker', *arguments], capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError('Isolated Docker operation failed: ' + arguments[0])
    return result.stdout


def identity(name):
    facts = json.loads(docker(['inspect', name]))[0]
    if not facts['State']['Running']:
        raise ValueError('The expected production service is not running')
    return {'id': facts['Id'], 'image': facts['Image'], 'startedAt': facts['State']['StartedAt']}


def validate_fixture(facts, identifier, run_id, stage):
    settings = facts.get('HostConfig', {})
    labels = facts.get('Config', {}).get('Labels') or {}
    mounts = facts.get('Mounts') or []
    expected = str(stage.resolve()).replace('\\', '/').lower()
    if (not re.fullmatch('[0-9a-f]{64}', identifier) or not re.fullmatch('[0-9a-f]{12}', run_id)
            or facts.get('Id') != identifier or labels.get(LABEL) != KIND or labels.get(RUN_LABEL) != run_id
            or settings.get('NetworkMode') != 'none' or settings.get('PortBindings')
            or settings.get('Privileged') or not settings.get('ReadonlyRootfs')
            or settings.get('Memory') != 256 * 1024 ** 2 or settings.get('NanoCpus') != 10 ** 9
            or len(mounts) != 1 or mounts[0].get('RW') or mounts[0].get('Type') != 'bind'
            or mounts[0].get('Destination') != '/fixture-source'
            or str(mounts[0].get('Source', '')).replace('\\', '/').lower() != expected):
        raise ValueError('Only the owned, network-none activity test fixture may be controlled')
    return facts


def stage_sources(root, stage):
    files = []
    for directory, patterns in [('crawler', ['*.py']), ('social-publisher', ['*.mjs', 'Dockerfile'])]:
        for pattern in patterns:
            files.extend(sorted((root / directory).glob(pattern)))
    manifest = {}
    for path in sorted(set(files)):
        relative = path.relative_to(root)
        destination = stage / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        content = path.read_bytes()
        destination.write_bytes(content)
        manifest[relative.as_posix()] = hashlib.sha256(content).hexdigest()
    return manifest


def validate_source_root(source_root, roles):
    entrypoints = {'source': 'crawler/gying_crawler.py', 'publisher': 'social-publisher/index.mjs'}
    if not roles or len(set(roles)) != len(roles) or any(role not in entrypoints for role in roles):
        raise ValueError('Select each known service at most once')
    if any(not (source_root / entrypoints[role]).is_file() for role in roles):
        raise ValueError('Explicit source tree is missing a selected service entrypoint')


def main():
    parser = argparse.ArgumentParser(description='Plan-first source/publisher regression in cached production runtimes, without external network or state')
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--run', action='store_true')
    parser.add_argument('--source-root', type=Path)
    parser.add_argument('--role', choices=sorted(SERVICES), action='append')
    args = parser.parse_args()
    root = Path(subprocess.check_output(['git', 'rev-parse', '--show-toplevel'], text=True).strip())
    source_root = args.source_root.resolve() if args.source_root else root
    roles = args.role or list(SERVICES)
    validate_source_root(source_root, roles)
    production = {role: identity(name) for role, name in SERVICES.items()}
    for item in production.values():
        image = json.loads(docker(['image', 'inspect', item['image']]))[0]
        if any(re.search(r'COOKIE|PASSWORD|SECRET|TOKEN|API_KEY', entry.split('=', 1)[0], re.I)
               and entry.split('=', 1)[-1] for entry in image['Config'].get('Env') or []):
            raise ValueError('Cached image contains private environment values')
    protocol = {'production': production, 'roles': roles, 'network': 'none', 'cpus': 1, 'memoryBytes': 256 * 1024 ** 2,
                'hostPorts': [], 'productionMounts': [], 'sourceReadOnly': True,
                'checks': [dict(source='complete crawler unittest discovery',
                                publisher='all publisher node tests in the deployed Node runtime')[role] for role in roles],
                'limitations': ['No production database, credentials, login, transfers or external publication',
                                'Test success is not an overhead, real duty or lifecycle admission gate'],
                'productionReady': False}
    print(json.dumps(protocol, ensure_ascii=False, indent=2), flush=True)
    if not args.run:
        return 0
    output = args.output.resolve()
    if output.exists():
        raise ValueError('Refusing to overwrite earlier evidence')
    output.mkdir(parents=True)
    stage = output / 'source'
    protocol['sourceRoot'] = str(source_root)
    protocol['sourceManifest'] = stage_sources(source_root, stage)
    protocol['toolSha256'] = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
    (output / 'protocol.json').write_text(json.dumps(protocol, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    result = {'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'runs': [], 'cleanup': [],
              'productionChanged': None, 'productionReady': False}
    try:
        for role in roles:
            run_id = uuid.uuid4().hex[:12]
            command = ['create', '--pull', 'never', '--network', 'none', '--read-only', '--cap-drop', 'ALL',
                       '--security-opt', 'no-new-privileges', '--memory', '256m', '--cpus', '1', '--pids-limit', '128',
                       '--label', LABEL + '=' + KIND, '--label', RUN_LABEL + '=' + run_id,
                       '--tmpfs', '/tmp:rw,noexec,nosuid,size=32m,mode=1777',
                       '--mount', 'type=bind,source=' + str(stage) + ',target=/fixture-source,readonly',
                       '--env', 'PYTHONDONTWRITEBYTECODE=1', '--env', 'GYING_ACTIVITY_ENABLED=false',
                       '--env', 'SOCIAL_ACTIVITY_ENABLED=false', '--entrypoint', 'sh', production[role]['image'], '-ec']
            if role == 'source':
                command += ['cd /fixture-source && python -m unittest discover -s crawler -p "test*.py" -v']
            else:
                command += ['cp -R /fixture-source/social-publisher /tmp/publisher && ln -s /app/node_modules /tmp/publisher/node_modules && cd /tmp/publisher && node --test *.test.mjs']
            identifier = docker(command).decode().strip()
            try:
                validate_fixture(json.loads(docker(['inspect', identifier]))[0], identifier, run_id, stage)
                docker(['start', identifier])
                exit_code = int(docker(['wait', identifier], timeout=180).decode().strip())
                facts = validate_fixture(json.loads(docker(['inspect', identifier]))[0], identifier, run_id, stage)
                log = subprocess.run(['docker', 'logs', identifier], capture_output=True, timeout=15)
                (output / (role + '-stdout.log')).write_bytes(log.stdout)
                (output / (role + '-stderr.log')).write_bytes(log.stderr)
                result['runs'].append({'role': role, 'image': production[role]['image'], 'fixture': identifier,
                                       'exit': exit_code, 'oom': facts['State']['OOMKilled'],
                                       'logBytes': len(log.stdout) + len(log.stderr)})
                if exit_code or facts['State']['OOMKilled'] or log.returncode:
                    raise RuntimeError('Isolated activity regression failed; inspect the bounded fixture logs')
            finally:
                facts = validate_fixture(json.loads(docker(['inspect', identifier]))[0], identifier, run_id, stage)
                if facts['State']['Running']:
                    docker(['stop', '--time', '15', identifier])
                docker(['rm', identifier])
                absent = not docker(['ps', '-aq', '--no-trunc', '--filter', 'id=' + identifier]).strip()
                result['cleanup'].append({'id': identifier, 'removed': absent})
                if not absent:
                    raise RuntimeError('Owned activity fixture remains')
        result['completed'] = True
    finally:
        result['productionChanged'] = {role: identity(name) for role, name in SERVICES.items()} != production
        result['completedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        (output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if result['productionChanged']:
        raise RuntimeError('Production identity changed during isolated tests')
    print(json.dumps(result, ensure_ascii=False, indent=2), flush=True)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
