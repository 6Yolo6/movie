"""Operate only on owned fixture seed volumes and an immutable poster verification copy."""

import hashlib
from contextlib import ExitStack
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
AUDIT_DATA_BUDGET = 128 * 1024 ** 2
AUDIT_INPUT_BUDGET = 16 * 1024 ** 2
AUDIT_PHASE_SECONDS = 180
TIMESTAMP_QUANTUM_NS = 1000000000
OPENAT2_SYSCALL = 437
RESOLVE_NO_LINKS_BENEATH = 0x0e
MARKER = '.fixture-owner'
NATIVE = {'data': Path('/native-data'), 'config': Path('/native-config')}
DESTINATION = {'data': Path('/destination-data'), 'config': Path('/destination-config')}


def fixture_limits(settings):
    scope = settings.get('inputScope', 'full-originals')
    if scope not in ('full-originals', 'bounded-seed-files'):
        raise ValueError('Unknown frozen fixture input scope')
    return (AUDIT_DATA_BUDGET, AUDIT_PHASE_SECONDS) if scope == 'bounded-seed-files' else (BUDGET, 1800)


def seed_file_group(row):
    if type(row['bytes']) is not int or row['bytes'] < 0:
        raise ValueError('Seed file cost requires a nonnegative byte count')
    kind = ('checkpoint' if checkpoint_path(row['role'], row['path']) else
            'internal' if row['role'] == 'config' or row['path'].startswith('.minio.sys/') else 'object')
    size = next((label for bound, label in ((4096, 'le4k'), (65536, 'le64k'), (131072, 'le128k'))
                 if row['bytes'] <= bound), 'gt128k')
    return kind + ':' + size


def fixture_resources():
    root = Path('/sys/fs/cgroup')
    memory = int((root / 'memory.max').read_text())
    swap = int((root / 'memory.swap.max').read_text())
    if memory != 128 * 1024 ** 2 or swap != 0:
        raise ValueError('Fixture worker must enforce 128 MiB RAM with no swap allowance')
    events = dict(line.split() for line in (root / 'memory.events').read_text().splitlines())
    return {'memoryMaxBytes': memory, 'swapMaxBytes': swap,
            'memoryPeakBytes': int((root / 'memory.peak').read_text()),
            'oomEvents': int(events['oom']), 'oomKillEvents': int(events['oom_kill'])}


def control():
    value = json.loads(Path('/work/control.json').read_text())
    if not re.fullmatch('[0-9a-f]{12}', value.get('runId', '')):
        raise ValueError('Fixture control identity is missing')
    return value


def owned_root(root, run_id):
    if root.is_symlink() or not root.is_dir() or root.resolve() != root:
        raise ValueError('Only an absolute owned fixture root may be used')
    descriptor = os.open(root / MARKER, os.O_RDONLY | getattr(os, 'O_NOFOLLOW', 0) | getattr(os, 'O_NONBLOCK', 0))
    with os.fdopen(descriptor, 'rb') as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_size != 12 or stream.read(13) != run_id.encode():
            raise ValueError('Only an absolute owned fixture root may be used')


def relative_parts(relative):
    if not isinstance(relative, str) or not relative or relative.startswith('/') or any(part in ('', '.', '..') for part in relative.split('/')):
        raise ValueError('Seed path must stay relative to its owned root')
    return relative.split('/')


def safe_path(root, relative):
    parts = relative_parts(relative)
    result = root.joinpath(*parts)
    if not root.is_absolute() or root.resolve() != root or not result.is_relative_to(root):
        raise ValueError('Seed path escapes its fixture root')
    current = root
    for number, part in enumerate(parts):
        current = current / part
        try:
            info = current.lstat()
        except FileNotFoundError:
            break
        if stat.S_ISLNK(info.st_mode) or getattr(info, 'st_file_attributes', 0) & getattr(stat, 'FILE_ATTRIBUTE_REPARSE_POINT', 0):
            raise ValueError('Seed entries and parents cannot be links')
        if number < len(parts) - 1 and not stat.S_ISDIR(info.st_mode):
            raise ValueError('Seed parents must be directories')
    return result


class AnchoredRoot:
    def __init__(self, root, run_id):
        import ctypes
        import platform
        if sys.platform != 'linux' or platform.machine() not in ('x86_64', 'aarch64'):
            raise ValueError('Anchored fixture paths require the verified Linux openat2 ABI')
        owned_root(root, run_id)
        self.descriptor = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC)
        try:
            marker = os.open(MARKER, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK, dir_fd=self.descriptor)
            try:
                info = os.fstat(marker)
                if not stat.S_ISREG(info.st_mode) or info.st_size != 12 or os.read(marker, 13) != run_id.encode():
                    raise ValueError('Anchored fixture ownership marker differs')
            finally:
                os.close(marker)
            class OpenHow(ctypes.Structure):
                _fields_ = [('flags', ctypes.c_uint64), ('mode', ctypes.c_uint64), ('resolve', ctypes.c_uint64)]
            self.how_type = OpenHow
            self.library = ctypes.CDLL(None, use_errno=True)
            self.library.syscall.argtypes = (ctypes.c_long, ctypes.c_int, ctypes.c_char_p, ctypes.POINTER(OpenHow), ctypes.c_size_t)
            self.library.syscall.restype = ctypes.c_long
            self.ctypes = ctypes
        except BaseException:
            os.close(self.descriptor)
            self.descriptor = None
            raise

    def __enter__(self):
        return self

    def __exit__(self, *arguments):
        if self.descriptor is not None:
            os.close(self.descriptor)
            self.descriptor = None

    def open_directory(self, relative):
        if relative == '.':
            return os.dup(self.descriptor)
        relative_parts(relative)
        encoded = os.fsencode(relative)
        if b'\0' in encoded or len(encoded) > 4095:
            raise ValueError('Anchored fixture path exceeds the kernel bound')
        how = self.how_type(flags=os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC, mode=0, resolve=RESOLVE_NO_LINKS_BENEATH)
        descriptor = self.library.syscall(OPENAT2_SYSCALL, self.descriptor, encoded, self.ctypes.byref(how), self.ctypes.sizeof(how))
        if descriptor < 0:
            number = self.ctypes.get_errno()
            raise OSError(number, 'Kernel rejected the anchored fixture directory')
        return descriptor

    def parent(self, relative):
        parts = relative_parts(relative)
        return self.open_directory('/'.join(parts[:-1]) or '.'), parts[-1]

    def mkdir(self, relative, include_parent=False):
        parent_info = None
        if relative != '.':
            descriptor, name = self.parent(relative)
            try:
                try:
                    os.mkdir(name, mode=0o700, dir_fd=descriptor)
                except FileExistsError:
                    pass
                if include_parent:
                    parent_info = os.fstat(descriptor)
            finally:
                os.close(descriptor)
        descriptor = self.open_directory(relative)
        try:
            info = os.fstat(descriptor)
            return (info, parent_info) if include_parent else info
        finally:
            os.close(descriptor)

    def stat_directory(self, relative):
        descriptor = self.open_directory(relative)
        try:
            return os.fstat(descriptor)
        finally:
            os.close(descriptor)

    def set_directory_time(self, relative, timestamp):
        descriptor = self.open_directory(relative)
        try:
            os.utime(descriptor, ns=(timestamp, timestamp))
            return os.fstat(descriptor)
        finally:
            os.close(descriptor)

    def copy_from(self, source, relative, row, replace=False):
        parent, name = self.parent(relative)
        temporary = name + '.seed-copy'
        created = False
        try:
            try:
                existing = os.stat(name, dir_fd=parent, follow_symlinks=False)
            except FileNotFoundError:
                existing = None
            if existing is not None and (not replace or not stat.S_ISREG(existing.st_mode)):
                raise ValueError('Refusing to overwrite an unverified destination seed file')
            descriptor = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_CLOEXEC, 0o600, dir_fd=parent)
            created = True
            try:
                source_descriptor = os.open(source, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK)
            except BaseException:
                os.close(descriptor)
                raise
            with os.fdopen(descriptor, 'wb') as output, os.fdopen(source_descriptor, 'rb') as stream:
                before = os.fstat(stream.fileno())
                if not stat.S_ISREG(before.st_mode) or before.st_size != row['bytes'] or before.st_mtime_ns != row['mtimeNs']:
                    raise ValueError('Native seed size or time differs before copying')
                shutil.copyfileobj(stream, output, 65536)
                after = os.fstat(stream.fileno())
                if (before.st_size, before.st_mtime_ns, before.st_ino) != (after.st_size, after.st_mtime_ns, after.st_ino):
                    raise ValueError('Native seed changed while copying')
                output.flush()
                os.fsync(output.fileno())
            os.utime(temporary, dir_fd=parent, ns=(row['mtimeNs'], row['mtimeNs']), follow_symlinks=False)
            descriptor = os.open(temporary, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC, dir_fd=parent)
            digest, info = file_hash_descriptor(descriptor, sync=True)
            if digest != row['sha256'] or info.st_size != row['bytes'] or info.st_mtime_ns != row['mtimeNs']:
                raise ValueError('Anchored seed bytes or normalized time differ')
            os.replace(temporary, name, src_dir_fd=parent, dst_dir_fd=parent)
            created = False
            os.fsync(parent)
            return info.st_blocks * 512
        finally:
            if created:
                os.unlink(temporary, dir_fd=parent)
            os.close(parent)


def checkpoint_path(role, relative):
    parts = relative.split('/')
    return role == 'data' and parts[:2] == ['.minio.sys', 'buckets'] and any(
        part.startswith(('.usage-cache.bin', '.usage.json', '.bloomcycle.bin', '.background-heal.json')) for part in parts[2:])


def file_hash(path):
    descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    return file_hash_descriptor(descriptor)


def file_hash_descriptor(descriptor, sync=False):
    digest = hashlib.sha256()
    total = 0
    with os.fdopen(descriptor, 'rb') as stream:
        before = os.fstat(stream.fileno())
        if not stat.S_ISREG(before.st_mode):
            raise ValueError('Seed entries must be regular files')
        while chunk := stream.read(65536):
            total += len(chunk)
            digest.update(chunk)
        if sync:
            os.fsync(stream.fileno())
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
            info = parent.lstat()
            if not stat.S_ISDIR(info.st_mode):
                raise ValueError('Seed directories cannot be symlinks')
            relative = parent.relative_to(root).as_posix()
            directories.append({'role': role, 'path': relative, 'mtimeNs': info.st_mtime_ns // TIMESTAMP_QUANTUM_NS * TIMESTAMP_QUANTUM_NS if normalize else info.st_mtime_ns,
                                'allocatedBytes': info.st_blocks * 512})
            for name in names:
                if parent == root and name == MARKER:
                    continue
                path = parent / name
                if normalize:
                    info = path.lstat()
                    if not stat.S_ISREG(info.st_mode):
                        raise ValueError('Seed entries must be regular files')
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
    digest = hashlib.sha256()
    digest.update(b'{')
    for number, (kind, fields) in enumerate((('directories', ('role', 'path', 'mtimeNs')),
                                            ('files', ('role', 'path', 'bytes', 'sha256', 'mtimeNs')))):
        if number:
            digest.update(b',')
        digest.update(('"' + kind + '":[').encode())
        for index, row in enumerate(manifest[kind]):
            if index:
                digest.update(b',')
            digest.update(json.dumps({name: row[name] for name in fields}, sort_keys=True, separators=(',', ':')).encode())
        digest.update(b']')
    digest.update(b'}')
    return digest.hexdigest()


def verify_complete_input(roots, run_id, manifest, progress=None, deadline=None, emit=None,
                          directory_api='path', restore_directory_times=False, directory_bounds=None):
    if directory_api not in ('path', 'anchored') or restore_directory_times and directory_api != 'anchored':
        raise ValueError('Directory restoration requires the owned anchored input audit')
    if deadline is not None and time.monotonic() > deadline:
        raise TimeoutError('Complete input audit exceeded the frozen phase deadline')
    expected = {}
    for kind in ('directories', 'files'):
        previous = None
        selected = {}
        for row in manifest[kind]:
            key = row['role'], row['path']
            if row['role'] not in roots or previous is not None and key <= previous:
                raise ValueError('Complete input entries must have unique canonical paths')
            if kind == 'files' or row['path'] != '.':
                relative_parts(row['path'])
            selected[key] = row
            previous = key
        expected[kind] = selected
    if input_digest(manifest) != manifest['inputSha256']:
        raise ValueError('Frozen complete input digest differs')
    counts = {'directories': 0, 'files': 0}
    file_costs = {}
    if progress is not None:
        progress['fileAuditCosts'] = file_costs
    allocated, payload = 0, 0
    last_emit = time.monotonic()
    def check_deadline():
        if deadline is not None and time.monotonic() > deadline:
            raise TimeoutError('Complete input audit exceeded the frozen phase deadline')

    def record_progress():
        nonlocal last_emit
        if progress is not None:
            progress['auditedDirectories'] = counts['directories']
            progress['auditedFiles'] = counts['files']
        if emit is not None and time.monotonic() - last_emit >= 2:
            emit()
            last_emit = time.monotonic()

    def audit_directory(role, relative, row, info):
        nonlocal allocated
        if not stat.S_ISDIR(info.st_mode) or info.st_mtime_ns != row['mtimeNs']:
            raise ValueError('Complete input directory type or time differs')
        if directory_bounds is not None and info.st_blocks * 512 > directory_bounds[(role, relative)]:
            raise ValueError('Complete input directory allocation exceeds its frozen bound')
        allocated += info.st_blocks * 512
        counts['directories'] += 1
        record_progress()

    def audit_file(row, digest, info):
        nonlocal allocated, payload
        if digest != row['sha256'] or info.st_size != row['bytes'] or info.st_mtime_ns != row['mtimeNs']:
            raise ValueError('Complete input file bytes, digest or time differs')
        allocated += info.st_blocks * 512
        payload += info.st_size
        record_file_cost(row)
        counts['files'] += 1
        record_progress()

    def measure_file(row, name, operation, *arguments, **keywords):
        group = file_costs.setdefault(seed_file_group(row), {'files': 0, 'bytes': 0, 'operations': {}})
        wall, cpu = time.perf_counter_ns(), time.process_time_ns()
        try:
            return operation(*arguments, **keywords)
        finally:
            details = group['operations'].setdefault(name, {'calls': 0, 'wallNanoseconds': 0, 'cpuNanoseconds': 0,
                                                          'maxWallNanoseconds': 0})
            elapsed = time.perf_counter_ns() - wall
            details['calls'] += 1
            details['wallNanoseconds'] += elapsed
            details['cpuNanoseconds'] += time.process_time_ns() - cpu
            details['maxWallNanoseconds'] = max(details['maxWallNanoseconds'], elapsed)

    def record_file_cost(row):
        group = file_costs[seed_file_group(row)]
        group['files'] += 1
        group['bytes'] += row['bytes']

    for role, root in roots.items():
        if directory_api == 'anchored':
            with AnchoredRoot(root, run_id) as anchored:
                pending = ['.']
                while pending:
                    check_deadline()
                    relative = pending.pop()
                    row = expected['directories'].pop((role, relative), None)
                    if row is None:
                        raise ValueError('Complete input contains an unexpected directory')
                    descriptor = anchored.open_directory(relative)
                    try:
                        with os.scandir(descriptor) as entries:
                            for entry in entries:
                                check_deadline()
                                if relative == '.' and entry.name == MARKER:
                                    continue
                                child = entry.name if relative == '.' else relative + '/' + entry.name
                                if entry.is_symlink():
                                    raise ValueError('Complete input entries cannot be links')
                                if entry.is_dir(follow_symlinks=False):
                                    if (role, child) not in expected['directories']:
                                        raise ValueError('Complete input contains an unexpected directory')
                                    pending.append(child)
                                else:
                                    file_row = expected['files'].pop((role, child), None)
                                    if file_row is None:
                                        raise ValueError('Complete input contains an unexpected file')
                                    file_descriptor = measure_file(file_row, 'open', os.open, entry.name,
                                                                   os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC,
                                                                   dir_fd=descriptor)
                                    digest, info = measure_file(file_row, 'hashAndStat', file_hash_descriptor, file_descriptor)
                                    audit_file(file_row, digest, info)
                        check_deadline()
                        if restore_directory_times:
                            os.utime(descriptor, ns=(row['mtimeNs'], row['mtimeNs']))
                        audit_directory(role, relative, row, os.fstat(descriptor))
                    finally:
                        os.close(descriptor)
            continue
        owned_root(root, run_id)
        for directory, children, names in os.walk(root, followlinks=False):
            check_deadline()
            parent = Path(directory)
            relative = parent.relative_to(root).as_posix()
            row = expected['directories'].pop((role, relative), None)
            if row is None:
                raise ValueError('Complete input contains an unexpected directory')
            audit_directory(role, relative, row, parent.lstat())
            for name in children:
                child = name if relative == '.' else relative + '/' + name
                if (role, child) not in expected['directories']:
                    raise ValueError('Complete input contains an unexpected directory or link')
            for name in names:
                if parent == root and name == MARKER:
                    continue
                check_deadline()
                child = name if relative == '.' else relative + '/' + name
                row = expected['files'].pop((role, child), None)
                if row is None:
                    raise ValueError('Complete input contains an unexpected file')
                digest, info = measure_file(row, 'openHashAndStat', file_hash, parent / name)
                audit_file(row, digest, info)
    check_deadline()
    if any(expected.values()):
        raise ValueError('Complete input is missing required files or directories')
    return {'inputSha256': manifest['inputSha256'], 'files': counts['files'], 'directories': counts['directories'],
            'allocatedBytes': allocated, 'payloadBytes': payload, 'fullContentAndNamespaceVerified': True,
            'directoryApi': directory_api, 'directoryTimesRestored': restore_directory_times, 'fileAuditCosts': file_costs}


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
        if (total != row['bytes'] or digest.hexdigest() != row['sha256'] or response.headers['Content-Type'] != row['representation']['contentType']
                or response.headers.get('ETag', '').strip('"') != row['representation']['etag']):
            raise ValueError('Fixture original content, MIME or ETag differs')
    finally:
        response.close()
        response.release_conn()


def prepare(settings):
    rows = json.loads(Path('/work/samples.json').read_text())
    budget, _ = fixture_limits(settings)
    bounded = settings.get('inputScope') == 'bounded-seed-files'
    if not (32 <= len(rows) <= 128 if bounded else 25 <= len(rows) <= 30000) or sum(row['bytes'] for row in rows) > (AUDIT_INPUT_BUDGET if bounded else budget):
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
    complete_checkpoint = (any('.usage-cache.bin' in row['path'] for row in checkpoint)
                           and any('.bloomcycle.bin' in row['path'] for row in checkpoint))
    if (sum(row['bytes'] for row in checkpoint) > CHECKPOINT_BUDGET
            or settings.get('inputScope') != 'bounded-seed-files' and not complete_checkpoint):
        raise ValueError('A bounded real scanner checkpoint is required')
    manifest['inputSha256'] = input_digest(manifest)
    Path('/work/seed-manifest.json').write_text(json.dumps(manifest, separators=(',', ':')))
    summary = {'files': len(manifest['files']), 'directories': len(manifest['directories']), 'allocatedBytes': manifest['allocatedBytes'],
               'payloadBytes': manifest['payloadBytes'], 'checkpointFiles': len(checkpoint),
               'checkpointBytes': sum(row['bytes'] for row in checkpoint), 'inputSha256': manifest['inputSha256'],
               'completeCheckpointShapePresent': complete_checkpoint,
               'filesystemTimestampQuantumNs': TIMESTAMP_QUANTUM_NS, 's3MetadataBytesUnchanged': True}
    Path('/work/seed-inventory-result.json').write_text(json.dumps(summary, indent=2) + '\n')
    for row in checkpoint:
        target = Path('/work/checkpoint') / row['role'] / row['path']
        copy_verified(safe_path(NATIVE[row['role']], row['path']), target, row)
    return summary


def transfer(settings):
    manifest = json.loads(Path('/work/seed-manifest.json').read_text())
    budget, phase_seconds = fixture_limits(settings)
    directory_api = settings.get('directoryApi', 'path')
    if directory_api not in ('path', 'anchored'):
        raise ValueError('Unknown verified seed transfer directory API')
    for root in [*NATIVE.values(), *DESTINATION.values()]:
        owned_root(root, settings['runId'])
    unit = max(4096, os.statvfs(DESTINATION['data']).f_frsize, os.statvfs(DESTINATION['config']).f_frsize)
    file_bounds = [((row['bytes'] + unit - 1) // unit + 1) * unit for row in manifest['files']]
    directory_bounds = {(row['role'], row['path']): row['allocatedBytes'] + 2 * unit for row in manifest['directories']}
    inflation = sum(max(0, bound - row['allocatedBytes']) for row, bound in zip(manifest['files'], file_bounds))
    bound = manifest['allocatedBytes'] + inflation + sum(directory_bounds.values()) + max(file_bounds) + CHECKPOINT_BUDGET + 8 * unit
    if bound > budget:
        raise ValueError('One-dataset verified transfer cannot fit its frozen data budget')
    progress = {'completed': False, 'arms': {}, 'directoryApi': directory_api, 'inputSha256': manifest['inputSha256'],
                'transferredFiles': 0, 'allocatedPeakUpperBound': bound, 'migrationAdmitted': False}
    deadline = time.monotonic() + phase_seconds
    with ExitStack() as stack:
        anchored = {role: stack.enter_context(AnchoredRoot(root, settings['runId'])) for role, root in DESTINATION.items()} if directory_api == 'anchored' else {}
        phase = ProbePhase(progress, 'transfer', 'create', deadline, 'transfer')
        for row in manifest['directories']:
            parent_info = None
            if anchored:
                info, parent_info = phase.call('anchoredMkdirAndStat', anchored[row['role']].mkdir, row['path'], include_parent=True)
            else:
                root = DESTINATION[row['role']]
                path = root if row['path'] == '.' else phase.call('safePath', safe_path, root, row['path'])
                phase.call('mkdir', path.mkdir, parents=True, exist_ok=True)
                info = phase.call('stat', path.stat)
                if row['path'] != '.':
                    parent_info = phase.call('parentStat', path.parent.stat)
            if info.st_blocks * 512 > directory_bounds[(row['role'], row['path'])]:
                raise ValueError('Destination directory allocation exceeds its pre-copy bound')
            if parent_info is not None and parent_info.st_blocks * 512 > directory_bounds[(row['role'], Path(row['path']).parent.as_posix())]:
                raise ValueError('Destination parent allocation exceeds its pre-copy bound')
        phase.finish()
        phase = ProbePhase(progress, 'transfer', 'copy', deadline, 'transfer')
        for number, (row, file_bound) in enumerate(zip(manifest['files'], file_bounds), 1):
            source = phase.call('sourcePath', safe_path, NATIVE[row['role']], row['path'])
            digest, info = phase.call('sourceHash', file_hash, source)
            if digest != row['sha256'] or info.st_size != row['bytes'] or info.st_mtime_ns != row['mtimeNs']:
                raise ValueError('Native seed changed before its verified transfer')
            if anchored:
                allocated = phase.call('verifiedCopy', anchored[row['role']].copy_from, source, row['path'], row)
                relative = Path(row['path']).parent.as_posix()
                parent_info = phase.call('parentStat', anchored[row['role']].stat_directory, relative)
            else:
                target = phase.call('safePath', safe_path, DESTINATION[row['role']], row['path'])
                allocated = phase.call('verifiedCopy', copy_verified, source, target, row)
                relative = target.parent.relative_to(DESTINATION[row['role']]).as_posix()
                parent_info = phase.call('parentStat', target.parent.stat)
            if allocated > file_bound or parent_info.st_blocks * 512 > directory_bounds[(row['role'], relative)]:
                raise ValueError('Destination allocation exceeds the conservative seed bound')
            phase.call('removeVerifiedSource', source.unlink)
            progress['transferredFiles'] = number
        phase.finish()
        if not anchored:
            phase = ProbePhase(progress, 'transfer', 'metadata', deadline, 'transfer')
            for row in reversed(manifest['directories']):
                root = DESTINATION[row['role']]
                path = root if row['path'] == '.' else phase.call('safePath', safe_path, root, row['path'])
                phase.call('utime', os.utime, path, ns=(row['mtimeNs'], row['mtimeNs']), follow_symlinks=False)
                info = phase.call('stat', path.stat)
                if info.st_mtime_ns != row['mtimeNs'] or info.st_blocks * 512 > directory_bounds[(row['role'], row['path'])]:
                    raise ValueError('Transferred directory time or allocation differs')
            phase.finish()
        phase = ProbePhase(progress, 'transfer', 'restoreAndAudit' if anchored else 'audit', deadline, 'transfer')
        copied = phase.call('completeInputAudit', verify_complete_input, DESTINATION, settings['runId'], manifest,
                            progress, deadline, phase.flush, directory_api=directory_api,
                            restore_directory_times=bool(anchored), directory_bounds=directory_bounds)
        phase.finish()
        progress['completed'] = True
        phase.flush()
    return {'inputEqual': True, 'inputSha256': manifest['inputSha256'], 'files': copied['files'],
            'directories': copied['directories'], 'fileAuditCosts': copied['fileAuditCosts'],
            'destinationAllocatedBytes': copied['allocatedBytes'], 'allocatedPeakUpperBound': bound,
            'nativeFilesRemovedOnlyAfterVerification': True, 'directoryApi': directory_api, 'stages': progress['arms']['transfer']}


def restore(settings):
    manifest = json.loads(Path('/work/seed-manifest.json').read_text())
    _, phase_seconds = fixture_limits(settings)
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
    directory_api = settings.get('directoryApi', 'path')
    if directory_api == 'path':
        for row in reversed(manifest['directories']):
            root = DESTINATION[row['role']]
            path = root if row['path'] == '.' else safe_path(root, row['path'])
            os.utime(path, ns=(row['mtimeNs'], row['mtimeNs']), follow_symlinks=False)
            info = path.stat()
            if info.st_mtime_ns != row['mtimeNs']:
                raise ValueError('Replayed directory time differs')
    if not mismatch_detected:
        raise ValueError('Scanner checkpoint replay did not restore the complete input')
    audited = verify_complete_input(DESTINATION, settings['runId'], manifest, deadline=time.monotonic() + phase_seconds,
                                    directory_api=directory_api, restore_directory_times=directory_api == 'anchored')
    return {'checkpointMismatchDetected': True, 'completeInputRestored': True, 'inputSha256': manifest['inputSha256'],
            'files': audited['files'], 'directories': audited['directories'], 'fileAuditCosts': audited['fileAuditCosts']}


class ProbePhase:
    def __init__(self, report, arm, stage, deadline=None, mode='probe'):
        self.report = report
        self.started = time.monotonic()
        self.cpu_started = time.process_time()
        self.last_emit = self.started
        self.deadline = self.started + 60 if deadline is None else deadline
        self.mode = mode
        self.details = {'completed': False, 'operations': {}}
        report['arms'].setdefault(arm, {})[stage] = self.details
        self.flush()

    def flush(self):
        self.details['wallSeconds'] = time.monotonic() - self.started
        self.details['cpuSeconds'] = time.process_time() - self.cpu_started
        Path('/work/' + self.mode + '-progress.json').write_text(json.dumps(self.report, separators=(',', ':')))
        self.last_emit = time.monotonic()

    def call(self, name, operation, *arguments, **keywords):
        if time.monotonic() > self.deadline:
            self.flush()
            raise TimeoutError('Owned fixture exceeded its frozen phase deadline')
        started = time.perf_counter_ns()
        try:
            return operation(*arguments, **keywords)
        finally:
            details = self.details['operations'].setdefault(name, {'calls': 0, 'nanoseconds': 0})
            details['calls'] += 1
            details['nanoseconds'] += time.perf_counter_ns() - started
            if time.monotonic() - self.last_emit >= 2:
                self.flush()

    def finish(self):
        if time.monotonic() > self.deadline:
            self.flush()
            raise TimeoutError('Owned fixture exceeded its frozen phase deadline')
        self.details['completed'] = True
        self.flush()


def probe(settings):
    import resource
    selected = json.loads(Path('/work/probe-input.json').read_text())
    rows, files = selected['directories'], selected['files']
    directory_api = selected.get('directoryApi', 'path')
    if directory_api not in ('path', 'anchored'):
        raise ValueError('Unknown bounded directory probe API')
    if not 2 <= len(rows) <= 4096 or len(files) > 16 or sum(row['bytes'] for row in files) > 65536:
        raise ValueError('Directory probe exceeds its bounded metadata and checkpoint input')
    for root in [*NATIVE.values(), *DESTINATION.values()]:
        owned_root(root, settings['runId'])
    report = {'completed': False, 'arms': {}, 'inputSha256': selected['inputSha256'],
              'sampledDirectories': selected['sampledDirectories'], 'expandedDirectories': len(rows),
              'checkpointFiles': len(files), 'checkpointBytes': sum(row['bytes'] for row in files),
              'directoryApi': directory_api, 'fullTransferProven': False, 'migrationAdmitted': False}
    subset = {'directories': rows, 'files': files}
    subset['inputSha256'] = input_digest(subset)
    try:
        for arm, roots in (('native', NATIVE), ('9p', DESTINATION)):
            with ExitStack() as stack:
                anchored = {}
                if directory_api == 'anchored':
                    phase = ProbePhase(report, arm, 'openRoots')
                    anchored = {role: stack.enter_context(phase.call('ownedRoot', AnchoredRoot, root, settings['runId'])) for role, root in roots.items()}
                    phase.finish()
                phase = ProbePhase(report, arm, 'create')
                for row in rows:
                    if anchored:
                        phase.call('anchoredMkdir', anchored[row['role']].mkdir, row['path'])
                    else:
                        root = roots[row['role']]
                        path = root if row['path'] == '.' else phase.call('safePath', safe_path, root, row['path'])
                        phase.call('mkdir', path.mkdir, parents=True, exist_ok=True)
                phase.finish()
                phase = ProbePhase(report, arm, 'inspect')
                for row in rows:
                    if anchored:
                        info = phase.call('anchoredStat', anchored[row['role']].stat_directory, row['path'])
                    else:
                        root = roots[row['role']]
                        path = root if row['path'] == '.' else phase.call('safePath', safe_path, root, row['path'])
                        info = phase.call('stat', path.stat)
                    if info.st_blocks * 512 > row['allocatedBytes'] + 8192:
                        raise ValueError('Probe directory allocation exceeds its frozen source bound')
                phase.finish()
                phase = ProbePhase(report, arm, 'copyCheckpoint')
                for row in files:
                    source = phase.call('sourcePath', safe_path, Path('/probe-checkpoint'), row['role'] + '/' + row['path'])
                    digest, info = phase.call('sourceHash', file_hash, source)
                    if digest != row['sha256'] or info.st_size != row['bytes'] or info.st_mtime_ns != row['mtimeNs']:
                        raise ValueError('Read-only checkpoint differs from the frozen manifest')
                    if anchored:
                        phase.call('verifiedCopy', anchored[row['role']].copy_from, source, row['path'], row)
                    else:
                        target = phase.call('safePath', safe_path, roots[row['role']], row['path'])
                        phase.call('verifiedCopy', copy_verified, source, target, row)
                phase.finish()
                if not anchored:
                    phase = ProbePhase(report, arm, 'metadata')
                    for row in reversed(rows):
                        root = roots[row['role']]
                        path = root if row['path'] == '.' else phase.call('safePath', safe_path, root, row['path'])
                        phase.call('utime', os.utime, path, ns=(row['mtimeNs'], row['mtimeNs']), follow_symlinks=False)
                        info = phase.call('stat', path.stat)
                        if info.st_mtime_ns != row['mtimeNs']:
                            raise ValueError('Probe directory timestamp differs')
                    phase.finish()
                phase = ProbePhase(report, arm, 'restoreAndAudit' if anchored else 'completeInputAudit')
                audited = phase.call('fullSubsetAudit', verify_complete_input, roots, settings['runId'], subset,
                                     report, phase.deadline, phase.flush, directory_api=directory_api,
                                     restore_directory_times=bool(anchored),
                                     directory_bounds={(row['role'], row['path']): row['allocatedBytes'] + 8192 for row in rows})
                phase.details['inputSha256'] = audited['inputSha256']
                phase.details['files'] = audited['files']
                phase.details['directories'] = audited['directories']
                phase.finish()
        report['completed'] = True
        return report
    finally:
        report['processMaxRssBytes'] = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss * 1024
        Path('/work/probe-result.json').write_text(json.dumps(report, indent=2) + '\n')


def main():
    fixture_resources()
    settings = control()
    fixture_limits(settings)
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
    elif mode == 'probe':
        result = probe(settings)
    elif mode == 'audit':
        rows = json.loads(Path('/work/samples.json').read_text())
        budget, _ = fixture_limits(settings)
        bounded = settings.get('inputScope') == 'bounded-seed-files'
        if not (32 <= len(rows) <= 128 if bounded else 25 <= len(rows) <= 30000) or sum(row['bytes'] for row in rows) > (AUDIT_INPUT_BUDGET if bounded else budget):
            raise ValueError('The reopened fixture must verify the complete bounded original-image set')
        connection = client()
        wait_ready()
        for number, row in enumerate(rows, 1):
            verify_object(connection, row)
            if number % 1000 == 0:
                print(json.dumps({'auditedObjects': number}), flush=True)
        result = {'objects': len(rows), 'originalContentAndMimePassed': True, 'originalEtagsPassed': True}
    else:
        raise ValueError('Unknown owned seed worker mode')
    result['resourceLimits'] = fixture_resources()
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
