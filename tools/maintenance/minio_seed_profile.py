"""Check one full shared MinIO seed and scanner checkpoint within the existing fixture budget."""

import argparse
import collections
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import time
import uuid

import minio_idle_compare as EXISTING


TASK_LABEL = 'com.gying.fixture.task'
TASK = 'minio-common-input-v1'


def allocated_size(path):
    if os.name != 'nt':
        return path.stat().st_blocks * 512
    import ctypes
    from ctypes import wintypes
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel.GetCompressedFileSizeW.argtypes = [wintypes.LPCWSTR, ctypes.POINTER(wintypes.DWORD)]
    kernel.GetCompressedFileSizeW.restype = wintypes.DWORD
    high = wintypes.DWORD()
    ctypes.set_last_error(0)
    low = kernel.GetCompressedFileSizeW(str(path), ctypes.byref(high))
    error = ctypes.get_last_error()
    if low == 0xffffffff and error:
        raise ctypes.WinError(error)
    return (high.value << 32) | low


def host_storage(paths, destination):
    return {'vhdx': {str(path): {'fileLengthBytes': path.stat().st_size, 'allocatedBytes': allocated_size(path)} for path in paths},
            'destinationVolumeFreeBytes': shutil.disk_usage(destination).free,
            'vhdxVolumeFreeBytes': {str(path.anchor): shutil.disk_usage(path.parent).free for path in paths}}


def host_storage_growth(before, current):
    if set(before['vhdx']) != set(current['vhdx']):
        raise ValueError('Tracked Docker VHDX identities changed')
    growth = sum(max(0, current['vhdx'][name]['allocatedBytes'] - value['allocatedBytes']) for name, value in before['vhdx'].items())
    return growth + max(0, before['destinationVolumeFreeBytes'] - current['destinationVolumeFreeBytes'])


def bind_source(value):
    selected = str(value).replace('\\', '/').lower()
    translated = re.fullmatch(r'/run/desktop/mnt/host/([a-z])/(.+)', selected)
    if translated:
        return translated[1] + ':/' + translated[2]
    return selected


def validate_mounts(facts, expected):
    mounts = facts.get('Mounts') or []
    if len(mounts) != len(expected):
        raise ValueError('Only the declared fixture and read-only verification mounts are permitted')
    for mount in mounts:
        destination = mount.get('Destination')
        if destination not in expected:
            raise ValueError('Unknown shared-seed fixture mount')
        kind, source, writable = expected[destination]
        actual = mount.get('Name') if kind == 'volume' else bind_source(mount.get('Source', ''))
        selected = source if kind == 'volume' else bind_source(source)
        if mount.get('Type') != kind or actual != selected or mount.get('RW') is not writable:
            raise ValueError('Fixture mount source or writable scope differs')
    return facts


def owned(identifier, run_id, image=None):
    facts = EXISTING.owned(identifier, run_id)
    if facts['Config']['Labels'].get(TASK_LABEL) != TASK or image is not None and facts['Image'] != image:
        raise ValueError('Only the owned shared-seed fixture may be controlled')
    settings = facts['HostConfig']
    if (settings.get('Privileged') or settings.get('PortBindings') or settings.get('CapDrop') != ['ALL']
            or settings.get('PidsLimit') != 128 or not settings.get('ReadonlyRootfs')
            or settings.get('NanoCpus') != 10 ** 9 or settings.get('Memory') not in (128 * 1024 ** 2, 256 * 1024 ** 2)
            or settings.get('MemorySwap') != settings.get('Memory')
            or settings.get('NetworkMode') not in ('none', 'minio-common-seed-' + run_id)):
        raise ValueError('Shared-seed fixture security bounds changed')
    return facts


def verified_original_samples(receipt, manifest):
    if (any(receipt.get(name) is not True for name in ('complete', 'sourceReadOnly', 'sourceListingUnchanged', 'sourceRuntimeUnchanged'))
            or receipt.get('productionChanged') is not False):
        raise ValueError('The complete unchanged read-only verification copy is required')
    rows = EXISTING.full_copy_samples(manifest)
    total = sum(row['bytes'] for row in rows)
    for name, expected in (('copiedObjects', len(rows)), ('sourceObjects', len(rows)),
                           ('copiedBytes', total), ('sourceBytes', total)):
        if type(receipt.get(name)) is not int or receipt[name] != expected:
            raise ValueError('Original-image manifest does not match its complete verification receipt')
    return rows


def bounded_audit_samples(rows, count):
    if type(count) is not int or not 32 <= count <= 128 or len(rows) < count:
        raise ValueError('Choose 32 to 128 original objects for the bounded file-cost probe')
    rows = EXISTING.full_copy_samples(rows)
    ordered = sorted(rows, key=lambda row: (row['bytes'], row['key']))
    groups = {}
    for row in ordered:
        content_type = row['representation']['contentType']
        if not isinstance(content_type, str) or not content_type.startswith('image/'):
            raise ValueError('Bounded file-cost input must retain an original image content type')
        groups.setdefault(('prefix', row['key'].split('/', 1)[0]), row)
        groups.setdefault(('mime', content_type), row)
    selected = {row['key']: row for row in [ordered[0], ordered[-1], *groups.values()]}
    if len(selected) > count:
        raise ValueError('Bounded file-cost input cannot retain every original prefix and MIME')
    for index in range(count):
        row = ordered[index * (len(ordered) - 1) // (count - 1)]
        if len(selected) < count:
            selected.setdefault(row['key'], row)
    for row in ordered:
        if len(selected) == count:
            break
        selected.setdefault(row['key'], row)
    if sum(row['bytes'] for row in selected.values()) > 16 * 1024 ** 2:
        raise ValueError('Bounded file-cost images must fit the unchanged 16 MiB input cap')
    return sorted(selected.values(), key=lambda row: row['key'])


def full_input_proven(scope, completed, original_count, selected_count):
    return (scope == 'full-originals' and completed is True and type(original_count) is int
            and type(selected_count) is int and original_count >= 25 and original_count == selected_count)


def production_identities():
    result = {}
    for name in ('minio-server', 'gying-movie-backend-1', 'gying-movie-gying-source-1', 'gying-movie-social-publisher-1'):
        facts = EXISTING.inspect(name)
        result[name] = {field: facts[field] for field in ('Id', 'Image')}
        result[name]['StartedAt'] = facts['State']['StartedAt']
        result[name]['Running'] = facts['State']['Running']
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--copy', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--directory-api', choices=('path', 'anchored'), default='path')
    parser.add_argument('--vhdx', type=Path, action='append', default=[])
    parser.add_argument('--audit-objects', type=int, default=0)
    parser.add_argument('--run', action='store_true')
    arguments = parser.parse_args()
    repo = Path(EXISTING.command(['git', 'rev-parse', '--show-toplevel'])).resolve()
    copy = arguments.copy.resolve(strict=True)
    receipt = json.loads((copy / 'result.json').read_text())
    if receipt.get('complete') is not True or receipt.get('productionChanged') is not False or receipt.get('sourceReadOnly') is not True:
        raise ValueError('The complete original verification copy is required')
    copy_volume = receipt['verificationVolume']
    volume = json.loads(EXISTING.command(['docker', 'volume', 'inspect', copy_volume]))[0]
    if volume['Labels'].get('com.gying.fixture') != 'poster-verification-copy' or volume['Labels'].get('com.gying.fixture.run') != receipt['runId']:
        raise ValueError('Original verification volume ownership differs')
    manifest_bytes = (copy / 'object-manifest.json').read_bytes()
    originals = verified_original_samples(receipt, json.loads(manifest_bytes))
    bounded = arguments.audit_objects != 0
    rows = bounded_audit_samples(originals, arguments.audit_objects) if bounded else originals
    scope = 'bounded-seed-files' if bounded else 'full-originals'
    if bounded and arguments.directory_api != 'anchored':
        raise ValueError('The bounded file-cost probe requires the verified anchored directory API')
    before = EXISTING.inspect('minio-server')
    production_before = production_identities()
    if not all(facts['Running'] for facts in production_before.values()):
        raise ValueError('Required production services must be running before the isolated fixture')
    image = before['Image']
    worker_image = EXISTING.inspect('gying-movie-gying-source-1')['Image']
    source = repo / 'tools/benchmarks/minio_seed_worker.py'
    contents = source.read_bytes()
    worker_api = EXISTING.module(source, 'seed_fixture_scope')
    data_budget, phase_seconds = worker_api.fixture_limits({'inputScope': scope})
    if source.read_bytes() != contents:
        raise ValueError('Fixture worker changed while freezing its scope and budget')
    vhdx_paths = [path.resolve(strict=True) for path in arguments.vhdx]
    if len(vhdx_paths) > 4 or len(set(vhdx_paths)) != len(vhdx_paths) or any(not path.is_file() or path.suffix.lower() != '.vhdx' for path in vhdx_paths):
        raise ValueError('Only distinct existing Docker VHDX files may be measured')
    if arguments.directory_api == 'anchored' and not vhdx_paths:
        raise ValueError('The new full anchored feasibility run requires explicit Docker VHDX accounting')
    protocol = {'sourceImage': image, 'workerImage': worker_image, 'sourceMinio': before['Id'],
                'inputScope': scope, 'originalObjects': len(originals), 'fullTransferProven': False,
                'scannerCheckpointRequired': not bounded,
                'selectedPrefixes': dict(collections.Counter(row['key'].split('/', 1)[0] for row in rows)),
                'selectedContentTypes': dict(collections.Counter(row['representation']['contentType'] for row in rows)),
                'workerSha256': hashlib.sha256(contents).hexdigest(), 'directoryApi': arguments.directory_api,
                'toolSha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                'manifestSha256': hashlib.sha256(manifest_bytes).hexdigest(), 'objects': len(rows),
                'originalBytes': sum(row['bytes'] for row in rows), 'dataBudgetBytes': data_budget,
                'checkpointBudgetBytes': 64 * 1024 ** 2, 'minioCpu': 1, 'minioMemoryBytes': 256 * 1024 ** 2,
                'workerCpu': 1, 'workerMemoryBytes': 128 * 1024 ** 2, 'phaseBudgetSeconds': phase_seconds,
                'workerSwapBytes': 0, 'minioSwapBytes': 0,
                'hostPorts': [], 'productionMounts': [], 'migrationAdmitted': False,
                'hostVhdxPaths': [str(path) for path in vhdx_paths],
                'steps': ['one native verified import', 'stopped seed snapshot', 'verified filewise transfer',
                          'reopen and complete selected original S3 content/MIME/ETag audit']
                         + ([] if bounded else ['stopped checkpoint replay and complete input equality']),
                'limitations': ['Fixture feasibility only, no CPU ratio or production cutover',
                                'A bounded file-cost probe never proves full input equality, full-size transfer, or migration benefit',
                                'Filesystem times normalize to the observed 9P whole-second resolution before either arm; S3 metadata bytes do not change',
                                'Only owned fixture source files are removed after verified copying; original verification volume stays read-only']}
    print(json.dumps(protocol, indent=2), flush=True)
    if not arguments.run:
        return 0
    output = arguments.output.resolve()
    if output.exists() or output == repo or output.is_relative_to(repo):
        raise ValueError('Use a new shared-seed evidence directory outside the workspace')
    parent = output.parent
    while not parent.exists():
        parent = parent.parent
    if shutil.disk_usage(parent).free < data_budget + 64 * 1024 ** 2:
        raise RuntimeError('The existing fixture filesystem cannot fit its frozen data and diagnostic reserve')
    storage_before = host_storage(vhdx_paths, parent) if vhdx_paths else None
    if vhdx_paths and any(path.anchor.lower() == output.anchor.lower() for path in vhdx_paths):
        raise ValueError('This accounting protocol requires separate destination and Docker host volumes')
    if vhdx_paths and any(shutil.disk_usage(path.parent).free < data_budget for path in vhdx_paths):
        raise ValueError('Existing Docker storage cannot fit the unchanged fixture reserve')
    output.mkdir(parents=True)
    run_id = uuid.uuid4().hex[:12]
    (output / 'worker.py').write_bytes(contents)
    (output / 'tool.py').write_bytes(Path(__file__).read_bytes())
    (output / 'samples.json').write_text(json.dumps(rows))
    (output / 'control.json').write_text(json.dumps({'runId': run_id, 'copyRunId': receipt['runId'],
                                                  'directoryApi': arguments.directory_api, 'inputScope': scope}))
    (output / 'protocol.json').write_text(json.dumps(protocol, indent=2) + '\n')
    destinations = {name: output / name for name in ('data', 'config')}
    for name, directory in destinations.items():
        directory.mkdir()
        (output / (directory.name + '.owner')).write_text(run_id)
    result = {'runId': run_id, 'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'completed': False,
              'productionChanged': None, 'migrationAdmitted': False, 'fullTransferProven': False, 'checkpointReplayProven': False,
              'inputScope': scope, 'productionBefore': production_before, 'phases': {}}
    if storage_before is not None:
        result['hostStorageBefore'] = storage_before
        result['hostStorageObservedPeakGrowthBytes'] = 0
    created, volumes = [], []
    network = None
    try:
        def sample_storage(mode):
            if storage_before is None:
                return
            observed = host_storage(vhdx_paths, output)
            growth = host_storage_growth(storage_before, observed)
            result['hostStorageObservedPeakGrowthBytes'] = max(result['hostStorageObservedPeakGrowthBytes'], growth)
            with (output / 'host-storage.jsonl').open('a') as stream:
                stream.write(json.dumps({'at': dt.datetime.now(dt.timezone.utc).isoformat(), 'mode': mode,
                                         'observedGrowthBytes': growth, **observed}, separators=(',', ':')) + '\n')
            if growth > data_budget:
                raise RuntimeError('Observed host physical growth exceeded the frozen fixture budget')
        for role in ('data', 'config'):
            name = 'minio-common-seed-' + role + '-' + run_id
            EXISTING.command(['docker', 'volume', 'create', '--label', 'com.gying.fixture=' + EXISTING.KIND,
                              '--label', 'com.gying.fixture.run=' + run_id, '--label', TASK_LABEL + '=' + TASK, name])
            volumes.append(name)
        network = 'minio-common-seed-' + run_id
        EXISTING.command(['docker', 'network', 'create', '--internal', '--label', 'com.gying.fixture=' + EXISTING.KIND,
                          '--label', 'com.gying.fixture.run=' + run_id, '--label', TASK_LABEL + '=' + TASK, network])
        common = ['--pull', 'never', '--label', 'com.gying.fixture=' + EXISTING.KIND,
                  '--label', 'com.gying.fixture.run=' + run_id, '--label', TASK_LABEL + '=' + TASK,
                  '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges', '--cpus', '1',
                  '--pids-limit', '128', '--user', '0:0', '--tmpfs', '/tmp:rw,nosuid,size=16m,mode=1777']
        access, secret = 'fixture-seed-operator', secrets.token_hex(24)
        alias = 'fixture-minio-' + run_id
        def worker(mode, connected=False):
            command = ['docker', 'create', *common, '--memory', '128m', '--memory-swap', '128m', '--network', network if connected else 'none',
                       '--mount', 'type=bind,source=' + str(output) + ',target=/work',
                       '--mount', 'type=volume,source=' + copy_volume + ',target=/poster-copy,readonly',
                       '--env', 'PYTHONDONTWRITEBYTECODE=1', '--env', 'FIXTURE_ENDPOINT=' + alias + ':9000',
                       '--env', 'FIXTURE_ACCESS=' + access, '--env', 'FIXTURE_SECRET=' + secret]
            if mode in ('prepare', 'audit'):
                command.extend(['--user', '10001:10001'])
            for role, volume_name in zip(('data', 'config'), volumes):
                command.extend(['--mount', 'type=volume,source=' + volume_name + ',target=/native-' + role,
                                '--mount', 'type=bind,source=' + str(destinations[role]) + ',target=/destination-' + role])
            command.extend([worker_image, 'python', '/work/worker.py', mode])
            identifier = EXISTING.command(command)
            created.append(identifier)
            expected = {'/work': ('bind', output, True), '/poster-copy': ('volume', copy_volume, False)}
            for role, volume_name in zip(('data', 'config'), volumes):
                expected['/native-' + role] = ('volume', volume_name, True)
                expected['/destination-' + role] = ('bind', destinations[role], True)
            validate_mounts(owned(identifier, run_id, worker_image), expected)
            EXISTING.command(['docker', 'start', identifier])
            started = time.monotonic()
            while owned(identifier, run_id, worker_image)['State']['Running']:
                sample_storage(mode)
                if time.monotonic() - started > phase_seconds:
                    raise TimeoutError('Owned seed worker exceeded its frozen phase budget')
                time.sleep(5)
                print(json.dumps({'seedPhase': mode, 'elapsedSeconds': round(time.monotonic() - started, 1)}), flush=True)
            facts = owned(identifier, run_id, worker_image)
            if facts['State']['ExitCode'] or facts['State']['OOMKilled']:
                failure = output / (mode + '-failure.json')
                if failure.is_file() and failure.stat().st_size <= 4096:
                    result['workerFailure'] = json.loads(failure.read_text())
                raise RuntimeError('Owned shared-seed worker failed')
            report = json.loads((output / (mode + '-result.json')).read_text())
            sample_storage(mode + '-completed')
            result['phases'][mode] = report
            return report
        def origin(native):
            command = ['docker', 'create', *common, '--memory', '256m', '--memory-swap', '256m', '--network', network, '--network-alias', alias,
                       '--env', 'MINIO_ROOT_USER=' + access, '--env', 'MINIO_ROOT_PASSWORD=' + secret]
            for role, destination in (('data', '/data'), ('config', '/root/.minio')):
                mount = ('type=volume,source=' + volumes[0 if role == 'data' else 1]) if native else ('type=bind,source=' + str(destinations[role]))
                command.extend(['--mount', mount + ',target=' + destination])
            command.extend([image, 'server', '/data', '--console-address', ':9001'])
            identifier = EXISTING.command(command)
            created.append(identifier)
            expected = {destination: ('volume', volumes[0 if role == 'data' else 1], True) if native
                        else ('bind', destinations[role], True)
                        for role, destination in (('data', '/data'), ('config', '/root/.minio'))}
            validate_mounts(owned(identifier, run_id, image), expected)
            EXISTING.command(['docker', 'start', identifier])
            return identifier
        worker('init')
        native = origin(True)
        worker('prepare', True)
        EXISTING.command(['docker', 'stop', '--time', '30', native])
        if owned(native, run_id, image)['State']['Running']:
            raise RuntimeError('Native fixture is still writing the seed')
        EXISTING.command(['docker', 'rm', native])
        created.remove(native)
        worker('snapshot')
        worker('transfer')
        reopened = origin(False)
        worker('audit', True)
        EXISTING.command(['docker', 'stop', '--time', '30', reopened])
        if owned(reopened, run_id, image)['State']['Running']:
            raise RuntimeError('Reopened fixture is still writing its checkpoint')
        if not bounded:
            worker('restore')
            result['checkpointReplayProven'] = True
        else:
            result['checkpointReplayNotAttempted'] = 'Bounded file-cost input does not require a complete scanner checkpoint'
        result['completed'] = True
        result['fullTransferProven'] = full_input_proven(scope, result['completed'], len(originals), len(rows))
    except BaseException as failure:
        result['failureType'] = type(failure).__name__
        raise
    finally:
        for identifier in reversed(created):
            facts = owned(identifier, run_id)
            if facts['State']['Running']:
                EXISTING.command(['docker', 'stop', '--time', '5', identifier])
            EXISTING.command(['docker', 'rm', identifier])
        for name in volumes:
            facts = json.loads(EXISTING.command(['docker', 'volume', 'inspect', name]))[0]
            if facts['Name'] != name or facts['Labels'].get('com.gying.fixture.run') != run_id or facts['Labels'].get(TASK_LABEL) != TASK:
                raise ValueError('Refusing to remove an unowned seed volume')
            EXISTING.command(['docker', 'volume', 'rm', name])
        for directory in destinations.values():
            EXISTING.remove_owned_directory(directory, output, run_id)
        if network is not None:
            facts = json.loads(EXISTING.command(['docker', 'network', 'inspect', network]))[0]
            if facts['Name'] != network or facts['Labels'].get('com.gying.fixture.run') != run_id or facts['Labels'].get(TASK_LABEL) != TASK:
                raise ValueError('Refusing to remove an unowned seed network')
            EXISTING.command(['docker', 'network', 'rm', network])
        result['productionAfter'] = production_identities()
        result['productionChanged'] = result['productionAfter'] != production_before
        result['fixturesRemoved'] = True
        result['finishedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        if storage_before is not None:
            result['hostStorageAfterCleanup'] = host_storage(vhdx_paths, output)
        (output / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
        print(json.dumps(result, indent=2), flush=True)
    if result['productionChanged'] or not result['completed']:
        raise RuntimeError('Shared-seed feasibility did not pass its complete-run gates')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
