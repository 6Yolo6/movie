"""Operate only on owned fixture seed volumes and an immutable poster verification copy."""

import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import sys
import time


BUDGET = 2 * 1024 ** 3
CHECKPOINT_BUDGET = 64 * 1024 ** 2
TIMESTAMP_QUANTUM_NS = 1000000000
MARKER = '.fixture-owner'
NATIVE = {'data': Path('/native-data'), 'config': Path('/native-config')}
DESTINATION = {'data': Path('/destination-data'), 'config': Path('/destination-config')}


def control():
    value = json.loads(Path('/work/control.json').read_text())
    if not re.fullmatch('[0-9a-f]{12}', value.get('runId', '')):
        raise ValueError('Fixture control identity is missing')
    return value


def owned_root(root, run_id):
    if root.is_symlink() or not root.is_dir() or root.resolve() != root or (root / MARKER).read_text() != run_id:
        raise ValueError('Only an absolute owned fixture root may be used')


def safe_path(root, relative):
    if not isinstance(relative, str) or not relative or relative.startswith('/') or any(part in ('', '.', '..') for part in relative.split('/')):
        raise ValueError('Seed path must stay relative to its owned root')
    result = root.joinpath(*relative.split('/'))
    if result.is_symlink() or not result.resolve().is_relative_to(root):
        raise ValueError('Seed path escapes its fixture root')
    for parent in result.parents:
        if parent == root:
            break
        if parent.is_symlink():
            raise ValueError('Seed parents cannot be symlinks')
    return result


def checkpoint_path(role, relative):
    parts = relative.split('/')
    return role == 'data' and parts[:2] == ['.minio.sys', 'buckets'] and any(
        part.startswith(('.usage-cache.bin', '.usage.json', '.bloomcycle.bin', '.background-heal.json')) for part in parts[2:])


def file_hash(path):
    descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    digest = hashlib.sha256()
    total = 0
    with os.fdopen(descriptor, 'rb') as stream:
        before = os.fstat(stream.fileno())
        if not stat.S_ISREG(before.st_mode):
            raise ValueError('Seed entries must be regular files')
        while chunk := stream.read(65536):
            total += len(chunk)
            digest.update(chunk)
        after = os.fstat(stream.fileno())
    if total != before.st_size or (before.st_size, before.st_mtime_ns, before.st_ino) != (after.st_size, after.st_mtime_ns, after.st_ino):
        raise ValueError('Seed file changed while it was read')
    return digest.hexdigest(), after


def inventory(roots, run_id, normalize=False):
    files, directories = [], []
    for role, root in roots.items():
        owned_root(root, run_id)
        for directory, children, names in os.walk(root, followlinks=False):
            children.sort()
            names.sort()
            parent = Path(directory)
            if parent.is_symlink():
                raise ValueError('Seed directories cannot be symlinks')
            info = parent.stat()
            relative = parent.relative_to(root).as_posix()
            directories.append({'role': role, 'path': relative, 'mtimeNs': info.st_mtime_ns // TIMESTAMP_QUANTUM_NS * TIMESTAMP_QUANTUM_NS if normalize else info.st_mtime_ns,
                                'allocatedBytes': info.st_blocks * 512})
            for name in names:
                if parent == root and name == MARKER:
                    continue
                path = parent / name
                info = path.lstat()
                if not stat.S_ISREG(info.st_mode):
                    raise ValueError('Seed entries must be regular files')
                if normalize:
                    os.utime(path, ns=(info.st_atime_ns // TIMESTAMP_QUANTUM_NS * TIMESTAMP_QUANTUM_NS,
                                      info.st_mtime_ns // TIMESTAMP_QUANTUM_NS * TIMESTAMP_QUANTUM_NS), follow_symlinks=False)
                digest, info = file_hash(path)
                files.append({'role': role, 'path': path.relative_to(root).as_posix(), 'bytes': info.st_size,
                              'sha256': digest, 'mtimeNs': info.st_mtime_ns, 'allocatedBytes': info.st_blocks * 512})
                if len(files) > 100000:
                    raise ValueError('Seed entry count exceeds the bounded protocol')
        if normalize:
            for entry in reversed([item for item in directories if item['role'] == role]):
                path = root if entry['path'] == '.' else safe_path(root, entry['path'])
                os.utime(path, ns=(entry['mtimeNs'], entry['mtimeNs']), follow_symlinks=False)
                if path.stat().st_mtime_ns != entry['mtimeNs']:
                    raise ValueError('Native directory time cannot represent the common timestamp quantum')
    files.sort(key=lambda item: (item['role'], item['path']))
    directories.sort(key=lambda item: (item['role'], item['path']))
    allocated = sum(item['allocatedBytes'] for item in [*files, *directories])
    return {'files': files, 'directories': directories, 'allocatedBytes': allocated,
            'payloadBytes': sum(item['bytes'] for item in files)}


def input_digest(manifest):
    selected = {'files': [{name: row[name] for name in ('role', 'path', 'bytes', 'sha256', 'mtimeNs')} for row in manifest['files']],
                'directories': [{name: row[name] for name in ('role', 'path', 'mtimeNs')} for row in manifest['directories']]}
    return hashlib.sha256(json.dumps(selected, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def copy_verified(source, destination, row, replace=False):
    if destination.exists() and not replace:
        raise ValueError('Refusing to overwrite a destination seed file')
    destination.parent.mkdir(parents=True, exist_ok=True)
    temporary = destination.with_name(destination.name + '.seed-copy')
    descriptor = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    try:
        source_descriptor = os.open(source, os.O_RDONLY | os.O_NOFOLLOW)
        with os.fdopen(descriptor, 'wb') as output, os.fdopen(source_descriptor, 'rb') as stream:
            shutil.copyfileobj(stream, output, 65536)
            output.flush()
            os.fsync(output.fileno())
        os.utime(temporary, ns=(row['mtimeNs'], row['mtimeNs']), follow_symlinks=False)
        digest, info = file_hash(temporary)
        if digest != row['sha256'] or info.st_size != row['bytes'] or info.st_mtime_ns != row['mtimeNs']:
            raise ValueError('Transferred bytes or normalized filesystem time differ')
        os.replace(temporary, destination)
        return info.st_blocks * 512
    finally:
        temporary.unlink(missing_ok=True)


def client():
    from minio import Minio
    endpoint = os.environ['FIXTURE_ENDPOINT']
    if not re.fullmatch(r'fixture-minio-[0-9a-f]{12}:9000', endpoint):
        raise ValueError('Only an owned internal MinIO endpoint is permitted')
    return Minio(endpoint, secure=False, access_key=os.environ['FIXTURE_ACCESS'], secret_key=os.environ['FIXTURE_SECRET'])


def wait_ready():
    import urllib.request
    endpoint = os.environ['FIXTURE_ENDPOINT']
    if not re.fullmatch(r'fixture-minio-[0-9a-f]{12}:9000', endpoint):
        raise ValueError('Only an owned internal MinIO readiness endpoint is permitted')
    for attempt in range(100):
        try:
            with urllib.request.urlopen('http://' + endpoint + '/minio/health/ready', timeout=1) as response:
                if response.status == 200:
                    return
        except (OSError, TimeoutError):
            time.sleep(.2)
    raise TimeoutError('Owned MinIO readiness did not finish within its startup budget')


def validate_original_metadata(row, metadata):
    if (metadata.get('key') != row['key'] or metadata.get('bytes') != row['bytes'] or metadata.get('sha256') != row['sha256']
            or any(metadata.get(name) != row['representation'][name] for name in ('contentType', 'etag', 'modifiedMillis'))
            or not re.fullmatch(r'[0-9a-f]{32}\.blob', metadata.get('blob', ''))):
        raise ValueError('Original verification metadata differs from the frozen manifest')
    return metadata['blob']


def verified_blob(row, copy_id):
    if Path('/poster-copy/.copy-run-id').read_text() != copy_id:
        raise ValueError('Original verification volume ownership differs')
    root = Path('/poster-copy/data')
    hashed = hashlib.sha256(row['key'].encode()).hexdigest()
    metadata_path = root / 'metadata' / (hashed + '.json')
    if metadata_path.is_symlink() or metadata_path.stat().st_size > 16384 or (root / 'pending' / (hashed + '.json')).exists():
        raise ValueError('Original verification metadata is not stable')
    metadata = json.loads(metadata_path.read_text())
    blob = validate_original_metadata(row, metadata)
    path = safe_path(root, 'blobs/' + hashed + '/' + blob)
    descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    stream = os.fdopen(descriptor, 'rb')
    if not stat.S_ISREG(os.fstat(stream.fileno()).st_mode) or os.fstat(stream.fileno()).st_size != row['bytes']:
        stream.close()
        raise ValueError('Original verification blob size differs')
    return stream


def verify_object(connection, row):
    response = connection.get_object('gying', row['key'])
    digest, total = hashlib.sha256(), 0
    try:
        while chunk := response.read(65536):
            total += len(chunk)
            if total > row['bytes']:
                raise ValueError('Fixture object exceeds its verified size')
            digest.update(chunk)
        if total != row['bytes'] or digest.hexdigest() != row['sha256'] or response.headers['Content-Type'] != row['representation']['contentType']:
            raise ValueError('Fixture original content or MIME differs')
    finally:
        response.close()
        response.release_conn()


def prepare(settings):
    rows = json.loads(Path('/work/samples.json').read_text())
    if not 25 <= len(rows) <= 30000 or sum(row['bytes'] for row in rows) > BUDGET:
        raise ValueError('Full original-image input exceeds its fixed budget')
    connection = client()
    wait_ready()
    connection.make_bucket('gying')
    total = 0
    for number, row in enumerate(rows, 1):
        with verified_blob(row, settings['copyRunId']) as stream:
            uploaded = connection.put_object('gying', row['key'], stream, row['bytes'], content_type=row['representation']['contentType'])
        if uploaded.etag != row['representation']['etag']:
            raise ValueError('Fixture S3 ETag differs from the original representation')
        verify_object(connection, row)
        total += row['bytes']
        if number % 1000 == 0:
            print(json.dumps({'preparedObjects': number, 'originalBytes': total}), flush=True)
    return {'objects': len(rows), 'originalBytes': total, 'originalRepresentationsPassed': True}


def snapshot(settings):
    manifest = inventory(NATIVE, settings['runId'], normalize=True)
    checkpoint = [row for row in manifest['files'] if checkpoint_path(row['role'], row['path'])]
    if (sum(row['bytes'] for row in checkpoint) > CHECKPOINT_BUDGET or not any('.usage-cache.bin' in row['path'] for row in checkpoint)
            or not any('.bloomcycle.bin' in row['path'] for row in checkpoint)):
        raise ValueError('A bounded real scanner checkpoint is required')
    manifest['inputSha256'] = input_digest(manifest)
    Path('/work/seed-manifest.json').write_text(json.dumps(manifest, separators=(',', ':')))
    summary = {'files': len(manifest['files']), 'directories': len(manifest['directories']), 'allocatedBytes': manifest['allocatedBytes'],
               'payloadBytes': manifest['payloadBytes'], 'checkpointFiles': len(checkpoint),
               'checkpointBytes': sum(row['bytes'] for row in checkpoint), 'inputSha256': manifest['inputSha256'],
               'filesystemTimestampQuantumNs': TIMESTAMP_QUANTUM_NS, 's3MetadataBytesUnchanged': True}
    Path('/work/seed-inventory-result.json').write_text(json.dumps(summary, indent=2) + '\n')
    for row in checkpoint:
        target = Path('/work/checkpoint') / row['role'] / row['path']
        copy_verified(safe_path(NATIVE[row['role']], row['path']), target, row)
    return summary


def transfer(settings):
    manifest = json.loads(Path('/work/seed-manifest.json').read_text())
    for root in [*NATIVE.values(), *DESTINATION.values()]:
        owned_root(root, settings['runId'])
    unit = max(4096, os.statvfs(DESTINATION['data']).f_frsize, os.statvfs(DESTINATION['config']).f_frsize)
    file_bounds = [((row['bytes'] + unit - 1) // unit + 1) * unit for row in manifest['files']]
    directory_bounds = {(row['role'], row['path']): row['allocatedBytes'] + 2 * unit for row in manifest['directories']}
    inflation = sum(max(0, bound - row['allocatedBytes']) for row, bound in zip(manifest['files'], file_bounds))
    bound = manifest['allocatedBytes'] + inflation + sum(directory_bounds.values()) + max(file_bounds) + CHECKPOINT_BUDGET + 8 * unit
    if bound > BUDGET:
        raise ValueError('One-dataset verified transfer cannot fit the original 2 GiB budget')
    for row in manifest['directories']:
        root = DESTINATION[row['role']]
        (root if row['path'] == '.' else safe_path(root, row['path'])).mkdir(parents=True, exist_ok=True)
    for row in manifest['directories']:
        root = DESTINATION[row['role']]
        path = root if row['path'] == '.' else safe_path(root, row['path'])
        if path.stat().st_blocks * 512 > directory_bounds[(row['role'], row['path'])]:
            raise ValueError('Destination directory allocation exceeds its pre-copy bound')
    for number, (row, file_bound) in enumerate(zip(manifest['files'], file_bounds), 1):
        source = safe_path(NATIVE[row['role']], row['path'])
        target = safe_path(DESTINATION[row['role']], row['path'])
        digest, info = file_hash(source)
        if digest != row['sha256'] or info.st_size != row['bytes'] or info.st_mtime_ns != row['mtimeNs']:
            raise ValueError('Native seed changed before its verified transfer')
        allocated = copy_verified(source, target, row)
        if allocated > file_bound:
            raise ValueError('Destination allocation exceeds its conservative seed bound')
        parent = target.parent
        relative = parent.relative_to(DESTINATION[row['role']]).as_posix()
        if parent.stat().st_blocks * 512 > directory_bounds[(row['role'], relative)]:
            raise ValueError('Destination directory allocation exceeds the conservative bound')
        source.unlink()
        if number % 1000 == 0:
            print(json.dumps({'transferredFiles': number, 'allocatedPeakUpperBound': bound}), flush=True)
    for row in reversed(manifest['directories']):
        root = DESTINATION[row['role']]
        path = root if row['path'] == '.' else safe_path(root, row['path'])
        os.utime(path, ns=(row['mtimeNs'], row['mtimeNs']), follow_symlinks=False)
        if path.stat().st_mtime_ns != row['mtimeNs'] or path.stat().st_blocks * 512 > directory_bounds[(row['role'], row['path'])]:
            raise ValueError('Transferred directory time or allocation differs')
    copied = inventory(DESTINATION, settings['runId'])
    if input_digest(copied) != manifest['inputSha256']:
        raise ValueError('Complete data, checkpoint or normalized directory times differ')
    return {'inputEqual': True, 'inputSha256': manifest['inputSha256'], 'files': len(copied['files']),
            'destinationAllocatedBytes': copied['allocatedBytes'], 'allocatedPeakUpperBound': bound,
            'nativeFilesRemovedOnlyAfterVerification': True}


def restore(settings):
    manifest = json.loads(Path('/work/seed-manifest.json').read_text())
    for root in DESTINATION.values():
        owned_root(root, settings['runId'])
    checkpoint = [row for row in manifest['files'] if checkpoint_path(row['role'], row['path'])]
    selected = next(row for row in checkpoint if '.bloomcycle.bin' in row['path'])
    path = safe_path(DESTINATION[selected['role']], selected['path'])
    original = path.read_bytes()
    if not original:
        raise ValueError('A nonempty real scanner checkpoint is required')
    path.write_bytes(bytes([original[0] ^ 1]) + original[1:])
    mismatch_detected = file_hash(path)[0] != selected['sha256']
    expected = {(row['role'], row['path']) for row in manifest['files']}
    for role, root in DESTINATION.items():
        for directory, _, names in os.walk(root, followlinks=False):
            for name in names:
                current = Path(directory) / name
                relative = current.relative_to(root).as_posix()
                if checkpoint_path(role, relative) and (role, relative) not in expected:
                    safe_path(root, relative).unlink()
    for row in checkpoint:
        copy_verified(Path('/work/checkpoint') / row['role'] / row['path'], safe_path(DESTINATION[row['role']], row['path']), row, replace=True)
    for row in reversed(manifest['directories']):
        root = DESTINATION[row['role']]
        path = root if row['path'] == '.' else safe_path(root, row['path'])
        os.utime(path, ns=(row['mtimeNs'], row['mtimeNs']), follow_symlinks=False)
    if not mismatch_detected or input_digest(inventory(DESTINATION, settings['runId'])) != manifest['inputSha256']:
        raise ValueError('Scanner checkpoint replay did not restore the complete input')
    return {'checkpointMismatchDetected': True, 'completeInputRestored': True, 'inputSha256': manifest['inputSha256']}


def main():
    settings = control()
    mode = sys.argv[1]
    if mode == 'init':
        for root in [*NATIVE.values(), *DESTINATION.values()]:
            if root.is_symlink() or any(root.iterdir()):
                raise ValueError('Initialization requires new empty fixture roots')
            (root / MARKER).write_text(settings['runId'])
        result = {'initialized': True}
    elif mode == 'prepare':
        result = prepare(settings)
    elif mode == 'snapshot':
        result = snapshot(settings)
    elif mode == 'transfer':
        result = transfer(settings)
    elif mode == 'restore':
        result = restore(settings)
    elif mode == 'audit':
        rows = json.loads(Path('/work/audit-samples.json').read_text())
        if len(rows) != 80:
            raise ValueError('The reopened fixture must verify the frozen 80-object set')
        connection = client()
        wait_ready()
        for row in rows:
            verify_object(connection, row)
        result = {'objects': len(rows), 'originalContentAndMimePassed': True}
    else:
        raise ValueError('Unknown owned seed worker mode')
    Path('/work/' + mode + '-result.json').write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps({'mode': mode, **result}), flush=True)


if __name__ == '__main__':
    try:
        main()
    except BaseException as failure:
        mode = sys.argv[1] if len(sys.argv) > 1 else 'unknown'
        details = {'failureType': type(failure).__name__, 'mode': mode}
        if isinstance(failure, ValueError):
            details['check'] = str(failure)[:160]
        Path('/work/' + mode + '-failure.json').write_text(json.dumps(details) + '\n')
        print(json.dumps(details), flush=True)
        raise SystemExit(1)
