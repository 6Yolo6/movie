"""Attribute bounded fixture directory and checkpoint costs without importing MinIO objects."""

import argparse
import collections
import datetime as dt
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import time
import uuid

import minio_seed_profile as SEED


TASK = 'minio-transfer-probe-v1'
DATA_BUDGET = 64 * 1024 ** 2


def select_input(manifest, count, worker):
    if type(count) is not int or not 32 <= count <= 1024:
        raise ValueError('Choose 32 to 1024 evenly spaced seed directories')
    directories = manifest['directories']
    if not 2 <= len(directories) <= 100000 or worker.input_digest(manifest) != manifest['inputSha256']:
        raise ValueError('Frozen seed input digest or directory count differs')
    indexed = {}
    for row in directories:
        if row['role'] not in ('data', 'config') or type(row['allocatedBytes']) is not int or row['allocatedBytes'] < 0:
            raise ValueError('Seed directory role or allocation differs')
        if row['path'] != '.':
            worker.relative_parts(row['path'])
        if type(row['mtimeNs']) is not int or row['mtimeNs'] < 0 or row['mtimeNs'] % worker.TIMESTAMP_QUANTUM_NS:
            raise ValueError('Seed directory time must use the common resolution')
        key = row['role'], row['path']
        if key in indexed:
            raise ValueError('Seed directories must be unique')
        indexed[key] = row
    files = [row for row in manifest['files'] if worker.checkpoint_path(row['role'], row['path'])]
    if not 1 <= len(files) <= 16 or sum(row['bytes'] for row in files) > 65536:
        raise ValueError('Only a bounded real scanner checkpoint may be copied')
    sampled = directories if len(directories) <= count else [directories[index * (len(directories) - 1) // (count - 1)] for index in range(count)]
    selected = {(row['role'], row['path']) for row in sampled}
    selected.update((role, '.') for role in ('data', 'config'))
    for row in files:
        worker.relative_parts(row['path'])
        selected.add((row['role'], PurePosixPath(row['path']).parent.as_posix()))
    for role, relative in tuple(selected):
        for parent in PurePosixPath(relative).parents:
            selected.add((role, parent.as_posix()))
    if any(key not in indexed for key in selected) or len(selected) > 4096:
        raise ValueError('Probe parent directories are missing or exceed the bound')
    expanded = [indexed[key] for key in sorted(selected)]
    bound = 2 * sum(row['allocatedBytes'] + 8192 for row in expanded) + 4 * sum(row['bytes'] + 8192 for row in files)
    if bound > DATA_BUDGET:
        raise ValueError('Directory probe cannot fit its 64 MiB fixture budget')
    return {'inputSha256': manifest['inputSha256'], 'sampledDirectories': len(sampled), 'directories': expanded,
            'files': files, 'allocationUpperBoundBytes': bound,
            'sampleDepths': dict(sorted(collections.Counter(row['path'].count('/') + 1 for row in sampled).items()))}


def owned(identifier, run_id, image):
    facts = SEED.EXISTING.owned(identifier, run_id)
    settings = facts['HostConfig']
    if (facts['Image'] != image or facts['Config']['Labels'].get(SEED.TASK_LABEL) != TASK
            or settings.get('Privileged') or settings.get('PortBindings') or settings.get('CapDrop') != ['ALL']
            or settings.get('PidsLimit') != 128 or not settings.get('ReadonlyRootfs')
            or settings.get('NanoCpus') != 10 ** 9 or settings.get('Memory') != 128 * 1024 ** 2
            or settings.get('MemorySwap') != 128 * 1024 ** 2
            or settings.get('NetworkMode') != 'none' or 'no-new-privileges' not in settings.get('SecurityOpt', [])):
        raise ValueError('Only the pinned networkless transfer probe may be controlled')
    return facts


def identities():
    result = {}
    for name in ('minio-server', 'gying-movie-backend-1', 'gying-movie-gying-source-1', 'gying-movie-social-publisher-1'):
        facts = SEED.EXISTING.inspect(name)
        result[name] = {field: facts[field] for field in ('Id', 'Image')}
        result[name]['StartedAt'] = facts['State']['StartedAt']
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--seed', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--directories', type=int, default=512)
    parser.add_argument('--directory-api', choices=('path', 'anchored'), default='path')
    parser.add_argument('--run', action='store_true')
    arguments = parser.parse_args()
    repo = Path(SEED.EXISTING.command(['git', 'rev-parse', '--show-toplevel'])).resolve()
    seed = arguments.seed.resolve(strict=True)
    manifest_path = seed / 'seed-manifest.json'
    if manifest_path.is_symlink() or manifest_path.stat().st_size > 32 * 1024 ** 2:
        raise ValueError('Use a bounded frozen seed manifest')
    source = repo / 'tools/benchmarks/minio_seed_worker.py'
    code_paths = [Path('tools') / 'benchmarks/minio_seed_worker.py',
                  Path('tools') / 'maintenance/minio_transfer_profile.py',
                  Path('tools') / 'maintenance/minio_seed_profile.py',
                  Path('tools') / 'maintenance/minio_idle_compare.py',
                  Path('tools') / 'tests/test_minio_seed_profile.py',
                  Path('tools') / 'tests/test_minio_transfer_profile.py']
    code = {path.as_posix(): (repo / path).read_bytes() for path in code_paths}
    worker = SEED.EXISTING.module(source, 'transfer_probe_worker')
    manifest = json.loads(manifest_path.read_text())
    selected = select_input(manifest, arguments.directories, worker)
    selected['directoryApi'] = arguments.directory_api
    before = identities()
    image = before['gying-movie-gying-source-1']['Image']
    protocol = {'workerImage': image, 'workerSha256': hashlib.sha256(source.read_bytes()).hexdigest(),
                'toolSha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                'seedManifestSha256': hashlib.sha256(manifest_path.read_bytes()).hexdigest(),
                'runtimeTestSources': {name: hashlib.sha256(contents).hexdigest() for name, contents in code.items()},
                'inputSha256': manifest['inputSha256'], 'directoryApi': arguments.directory_api, 'sampledDirectories': selected['sampledDirectories'],
                'expandedDirectories': len(selected['directories']), 'sampleDepths': selected['sampleDepths'],
                'allocationUpperBoundBytes': selected['allocationUpperBoundBytes'], 'dataBudgetBytes': DATA_BUDGET,
                'cpu': 1, 'memoryBytes': 128 * 1024 ** 2, 'swapBytes': 0, 'stageBudgetSeconds': 60, 'workerBudgetSeconds': 480,
                'network': 'none', 'hostPorts': [], 'fullTransferProven': False, 'migrationAdmitted': False}
    print(json.dumps(protocol, indent=2), flush=True)
    if not arguments.run:
        return 0
    output = arguments.output.resolve()
    if output.exists() or output == repo or output.is_relative_to(repo) or output.is_relative_to(seed) or seed.is_relative_to(output):
        raise ValueError('Use a new evidence directory outside the workspace and frozen seed')
    parent = output.parent
    while not parent.exists():
        parent = parent.parent
    if shutil.disk_usage(parent).free < DATA_BUDGET + 32 * 1024 ** 2:
        raise ValueError('The existing host cannot fit the bounded probe')
    output.mkdir(parents=True)
    run_id = uuid.uuid4().hex[:12]
    (output / 'worker.py').write_bytes(source.read_bytes())
    (output / 'tool.py').write_bytes(Path(__file__).read_bytes())
    (output / 'protocol.json').write_text(json.dumps(protocol, indent=2) + '\n')
    (output / 'probe-input.json').write_text(json.dumps(selected, separators=(',', ':')))
    (output / 'control.json').write_text(json.dumps({'runId': run_id}))
    for relative, contents in code.items():
        destination = output / 'code' / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_bytes(contents)
    destinations = {role: output / role for role in ('data', 'config')}
    for role, directory in destinations.items():
        directory.mkdir()
        (output / (role + '.owner')).write_text(run_id)
    result = {'runId': run_id, 'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'completed': False,
              'fullTransferProven': False, 'migrationAdmitted': False, 'productionBefore': before}
    volumes, containers = [], []
    try:
        mounts = {'/work': ('bind', output, True), '/probe-checkpoint': ('bind', seed / 'checkpoint', False),
                  '/code': ('bind', output / 'code', False)}
        for role in ('data', 'config'):
            name = 'minio-transfer-' + role + '-' + run_id
            SEED.EXISTING.command(['docker', 'volume', 'create', '--label', 'com.gying.fixture=' + SEED.EXISTING.KIND,
                                  '--label', 'com.gying.fixture.run=' + run_id, '--label', SEED.TASK_LABEL + '=' + TASK, name])
            volumes.append(name)
            mounts['/native-' + role] = ('volume', name, True)
            mounts['/destination-' + role] = ('bind', destinations[role], True)
        for mode in ('tests', 'init', 'probe'):
            command = ['docker', 'create', '--pull', 'never', '--label', 'com.gying.fixture=' + SEED.EXISTING.KIND,
                       '--label', 'com.gying.fixture.run=' + run_id, '--label', SEED.TASK_LABEL + '=' + TASK,
                       '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges', '--cpus', '1',
                       '--memory', '128m', '--memory-swap', '128m', '--network', 'none', '--pids-limit', '128', '--user', '0:0',
                       '--tmpfs', '/tmp:rw,nosuid,size=16m,mode=1777', '--env', 'PYTHONDONTWRITEBYTECODE=1']
            for destination, (kind, path, writable) in mounts.items():
                command.extend(['--mount', 'type=' + kind + ',source=' + str(path) + ',target=' + destination + ('' if writable else ',readonly')])
            if mode == 'tests':
                command.extend(['--workdir', '/code', image, 'python', '-m', 'unittest',
                                'tools.tests.test_minio_seed_profile', 'tools.tests.test_minio_transfer_profile', '-v'])
            else:
                command.extend([image, 'python', '/work/worker.py', mode])
            identifier = SEED.EXISTING.command(command)
            containers.append(identifier)
            SEED.validate_mounts(owned(identifier, run_id, image), mounts)
            SEED.EXISTING.command(['docker', 'start', identifier])
            started = time.monotonic()
            while owned(identifier, run_id, image)['State']['Running']:
                if time.monotonic() - started > 480:
                    raise TimeoutError('Owned transfer probe exceeded its frozen worker budget')
                time.sleep(2)
            facts = owned(identifier, run_id, image)
            if mode == 'tests':
                observed = subprocess.run(['docker', 'logs', identifier], capture_output=True, timeout=30, check=True)
                if len(observed.stdout) + len(observed.stderr) > 65536:
                    raise ValueError('Runtime test receipt exceeds its bounded log size')
                logs = observed.stdout.decode('utf-8') + observed.stderr.decode('utf-8')
                count = re.search(r'^Ran ([0-9]+) tests? in ', logs, re.MULTILINE)
                result['runtimeTests'] = {'exitCode': facts['State']['ExitCode'], 'oomKilled': facts['State']['OOMKilled'],
                                          'tests': int(count[1]) if count is not None else None,
                                          'image': image, 'sources': protocol['runtimeTestSources']}
                (output / 'runtime-tests.txt').write_text(logs)
                if count is None or re.search(r'^OK$', logs, re.MULTILINE) is None:
                    raise ValueError('Every frozen runtime test must run without skips')
            if facts['State']['ExitCode'] or facts['State']['OOMKilled']:
                raise RuntimeError('Owned transfer probe did not complete its bounded stages')
        result['probe'] = json.loads((output / 'probe-result.json').read_text())
        result['completed'] = result['probe']['completed']
    except BaseException as failure:
        result['failureType'] = type(failure).__name__
        report = output / 'probe-result.json'
        if report.is_file():
            result['probe'] = json.loads(report.read_text())
        raise
    finally:
        for identifier in reversed(containers):
            facts = owned(identifier, run_id, image)
            if facts['State']['Running']:
                SEED.EXISTING.command(['docker', 'stop', '--time', '5', identifier])
            SEED.EXISTING.command(['docker', 'rm', identifier])
        for name in volumes:
            facts = json.loads(SEED.EXISTING.command(['docker', 'volume', 'inspect', name]))[0]
            if facts['Name'] != name or facts['Labels'].get('com.gying.fixture.run') != run_id or facts['Labels'].get(SEED.TASK_LABEL) != TASK:
                raise ValueError('Refusing to remove an unowned transfer volume')
            SEED.EXISTING.command(['docker', 'volume', 'rm', name])
        for directory in destinations.values():
            SEED.EXISTING.remove_owned_directory(directory, output, run_id)
        result['productionAfter'] = identities()
        result['productionChanged'] = result['productionAfter'] != before
        result['fixturesRemoved'] = not SEED.EXISTING.command(['docker', 'ps', '-aq', '--filter', 'label=com.gying.fixture.run=' + run_id]) and not SEED.EXISTING.command(['docker', 'volume', 'ls', '-q', '--filter', 'label=com.gying.fixture.run=' + run_id])
        result['finishedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        (output / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
        print(json.dumps(result, indent=2), flush=True)
    if not result['completed'] or result['productionChanged'] or not result['fixturesRemoved']:
        raise RuntimeError('Transfer probe evidence or cleanup is incomplete')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
