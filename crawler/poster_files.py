import hashlib
import io
import logging
import json
import os
from pathlib import Path
import re
import stat
import threading
import time
import uuid
from contextlib import contextmanager
from dataclasses import dataclass

try:
    import fcntl
except ImportError:
    fcntl = None


MAX_METADATA_BYTES = 16384
HEADER_NAME = re.compile(r"(?:cache-control|content-disposition|content-encoding|content-language|expires|x-amz-meta-[!#$%&'*+.^_`|~0-9a-z-]+)", re.IGNORECASE)
LOGGER = logging.getLogger(__name__)


def key_hash(key):
    if not isinstance(key, str) or not key or len(key.encode('utf-8')) > 1024:
        raise ValueError('Invalid poster object key')
    return hashlib.sha256(key.encode('utf-8')).hexdigest()


def representation(content_type, etag, modified_millis, headers=None):
    if not isinstance(content_type, str) or not content_type.strip() or len(content_type) > 255 or '\r' in content_type or '\n' in content_type:
        raise ValueError('Invalid poster content type')
    if etag is not None and (not isinstance(etag, str) or not etag.strip() or len(etag) > 255 or any(ord(value) < 32 or ord(value) == 127 or value == '"' for value in etag)):
        raise ValueError('Invalid poster ETag')
    if type(modified_millis) is not int or modified_millis < 0:
        raise ValueError('Invalid poster modification time')
    selected = dict(headers or {})
    for name, value in selected.items():
        if not isinstance(name, str) or len(name) > 128 or not HEADER_NAME.fullmatch(name) or not isinstance(value, str) or len(value) > 8192 or '\r' in value or '\n' in value:
            raise ValueError('Invalid poster object header')
    return {'contentType': content_type, 'etag': etag, 'modifiedMillis': modified_millis, 'headers': selected}


@dataclass
class Source:
    stream: object
    size: int
    representation: dict

    def close(self):
        try:
            self.stream.close()
        finally:
            release = getattr(self.stream, 'release_conn', None)
            if release is not None:
                release()


class Image:
    def __init__(self, metadata, descriptor):
        self.metadata = metadata
        self.stream = os.fdopen(descriptor, 'rb')

    def verify(self):
        digest = hashlib.sha256()
        offset = 0
        while True:
            data = os.pread(self.stream.fileno(), 65536, offset)
            if not data:
                break
            offset += len(data)
            digest.update(data)
        if offset != self.metadata['bytes'] or digest.hexdigest() != self.metadata['sha256']:
            raise OSError('Poster content integrity check failed')

    def close(self):
        self.stream.close()

    def __enter__(self):
        return self

    def __exit__(self, *arguments):
        self.close()


class FilePosterStore:
    def __init__(self, directory, hook=None):
        if fcntl is None:
            raise OSError('Poster files require a native Linux filesystem and POSIX record locks')
        selected = Path(directory)
        if not directory or not selected.is_absolute() or selected.parent == selected:
            raise ValueError('Dedicated absolute poster directory is required')
        self.root = Path(os.path.normpath(str(selected)))
        self._locks = [threading.Lock() for unused in range(64)]
        self._hook = hook or (lambda phase: None)
        for component in (self.root, *self.root.parents):
            if component.is_symlink():
                raise OSError('Poster root must not traverse symbolic links')
        self._require_directory(self.root.parent)
        marker = self.root / '.gying-poster-files-v1'
        if self.root.exists():
            self._require_directory(self.root)
            if not marker.exists():
                if any(self.root.iterdir()):
                    raise OSError('Poster root is not an empty dedicated directory')
            elif marker.is_symlink() or marker.stat().st_size != 3 or marker.read_bytes() != b'v1\n':
                raise OSError('Poster root ownership marker is invalid')
        self._directory(self.root, 0o700)
        if not marker.exists():
            self._write_durable(marker, b'v1\n')
        for name, mode in [('metadata', 0o700), ('pending', 0o700), ('locks', 0o700), ('blobs', 0o755)]:
            self._directory(self.root / name, mode)
        for stripe in range(64):
            descriptor = os.open(self.root / 'locks' / (str(stripe) + '.lock'), os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
            os.close(descriptor)
        for path in (self.root / 'metadata', self.root / 'pending', self.root / 'locks', self.root / 'blobs', self.root, self.root.parent):
            self._sync(path)

    @staticmethod
    def _require_directory(path):
        try:
            valid = stat.S_ISDIR(path.lstat().st_mode)
        except OSError as failure:
            raise OSError('Poster directory is unavailable or unsafe') from failure
        if not valid:
            raise OSError('Poster directory is unavailable or unsafe')

    @classmethod
    def _directory(cls, path, mode):
        if path.is_symlink():
            raise OSError('Poster directory must not be a symbolic link')
        path.mkdir(mode=mode, exist_ok=True)
        cls._require_directory(path)
        path.chmod(mode)

    @staticmethod
    def _sync(path):
        descriptor = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            os.fsync(descriptor)
        finally:
            os.close(descriptor)

    @staticmethod
    def _write_durable(path, data):
        descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        with os.fdopen(descriptor, 'wb') as output:
            output.write(data)
            output.flush()
            os.fsync(output.fileno())

    @contextmanager
    def _locked(self, key):
        hashed = key_hash(key)
        stripe = int(hashed[-2:], 16) & 63
        with self._locks[stripe]:
            for path in (self.root, self.root / 'metadata', self.root / 'pending', self.root / 'blobs', self.root / 'locks'):
                self._require_directory(path)
            try:
                descriptor = os.open(self.root / 'locks' / (str(stripe) + '.lock'), os.O_WRONLY | os.O_NOFOLLOW)
            except OSError as failure:
                raise OSError('Poster lock file is unavailable or unsafe') from failure
            try:
                fcntl.lockf(descriptor, fcntl.LOCK_EX)
                yield hashed
            finally:
                os.close(descriptor)

    def _read_metadata(self, hashed, key):
        descriptor = os.open(self.root / 'metadata' / (hashed + '.json'), os.O_RDONLY | os.O_NOFOLLOW)
        with os.fdopen(descriptor, 'rb') as source:
            data = source.read(MAX_METADATA_BYTES + 1)
        if len(data) > MAX_METADATA_BYTES:
            raise OSError('Poster metadata exceeds size limit')
        try:
            metadata = json.loads(data)
            if metadata.get('key') != key or not re.fullmatch(r'[0-9a-f]{32}\.blob', metadata.get('blob', '')) or not re.fullmatch(r'[0-9a-f]{64}', metadata.get('sha256', '')) or type(metadata.get('bytes')) is not int or metadata['bytes'] < 0 or not metadata.get('etag'):
                raise ValueError('Invalid poster metadata')
            representation(metadata['contentType'], metadata['etag'], metadata['modifiedMillis'], metadata.get('headers'))
        except (ValueError, TypeError, KeyError, AttributeError) as failure:
            raise OSError('Poster metadata is invalid') from failure
        return metadata

    def put(self, key, data, content_type, etag=None, modified_millis=None, headers=None, origin_writer=None):
        selected = representation(content_type, etag, int(time.time() * 1000) if modified_millis is None else modified_millis, headers)
        with self._locked(key) as hashed:
            return self._put_locked(key, hashed, io.BytesIO(data), len(data), selected, origin_writer)

    def import_from(self, key, reader):
        with self._locked(key) as hashed:
            source = reader()
            try:
                if not source.representation.get('etag'):
                    raise OSError('Poster origin omitted its ETag')
                return self._put_locked(key, hashed, source.stream, source.size, source.representation, reconciliation=True)
            finally:
                source.close()

    def _put_locked(self, key, hashed, source, expected_bytes, selected, origin_writer=None, reconciliation=False):
        if type(expected_bytes) is not int or expected_bytes < 0:
            raise ValueError('Invalid poster length')
        selected = representation(selected['contentType'], selected.get('etag'), selected['modifiedMillis'], selected.get('headers'))
        pending = self.root / 'pending' / (hashed + '.json')
        if origin_writer is None and not reconciliation and os.path.lexists(pending):
            raise OSError('Poster mirror requires reconciliation before file writes')
        blob_directory = self.root / 'blobs' / hashed
        created = not blob_directory.exists()
        self._directory(blob_directory, 0o755)
        if created:
            self._sync(self.root / 'blobs')
        try:
            previous = self._read_metadata(hashed, key)
        except FileNotFoundError:
            previous = None
        blob = uuid.uuid4().hex + '.blob'
        destination = blob_directory / blob
        temporary = blob_directory / ('.' + blob + '.tmp')
        metadata_temporary = self.root / 'metadata' / ('.' + hashed + '.' + uuid.uuid4().hex + '.tmp')
        metadata_attempted = False
        try:
            sha256 = hashlib.sha256()
            md5 = hashlib.md5(usedforsecurity=False)
            length = 0
            descriptor = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
            with os.fdopen(descriptor, 'wb') as output:
                while True:
                    chunk = source.read(65536)
                    if not chunk:
                        break
                    length += len(chunk)
                    if length > expected_bytes:
                        raise OSError('Poster length exceeds declared size')
                    sha256.update(chunk)
                    md5.update(chunk)
                    output.write(chunk)
                if length != expected_bytes:
                    raise OSError('Poster length differs from declared size')
                output.flush()
                os.fsync(output.fileno())
            os.replace(temporary, destination)
            destination.chmod(0o644)
            self._sync_blob(destination, selected['modifiedMillis'])
            self._sync(blob_directory)
            self._hook('BLOB_DURABLE')
            selected['etag'] = selected['etag'] or md5.hexdigest()
            metadata = dict(selected, key=key, blob=blob, bytes=length, sha256=sha256.hexdigest())
            if origin_writer is not None:
                self._publish_json(pending, metadata)
                result = origin_writer(destination, dict(metadata))
                selected = representation(result['contentType'], result['etag'], result['modifiedMillis'], result.get('headers'))
                if not selected['etag']:
                    raise OSError('Poster origin omitted its ETag')
                metadata.update(selected)
                self._sync_blob(destination, selected['modifiedMillis'])
                self._sync(blob_directory)
            data = json.dumps(metadata, ensure_ascii=False, separators=(',', ':')).encode('utf-8')
            if len(data) > MAX_METADATA_BYTES:
                raise OSError('Poster metadata exceeds size limit')
            self._write_durable(metadata_temporary, data)
            metadata_attempted = True
            os.replace(metadata_temporary, self.root / 'metadata' / (hashed + '.json'))
            self._sync(self.root / 'metadata')
            self._hook('METADATA_DURABLE')
            if origin_writer is not None or reconciliation:
                pending.unlink(missing_ok=True)
                self._sync(pending.parent)
            if previous is not None:
                try:
                    (blob_directory / previous['blob']).unlink(missing_ok=True)
                except OSError as failure:
                    LOGGER.warning('Poster previous blob cleanup deferred: type=%s', type(failure).__name__)
            return metadata
        finally:
            temporary.unlink(missing_ok=True)
            metadata_temporary.unlink(missing_ok=True)
            if not metadata_attempted:
                destination.unlink(missing_ok=True)

    @staticmethod
    def _sync_blob(path, modified_millis):
        os.utime(path, ns=(modified_millis * 1000000, modified_millis * 1000000), follow_symlinks=False)
        descriptor = os.open(path, os.O_WRONLY | os.O_NOFOLLOW)
        try:
            os.fsync(descriptor)
        finally:
            os.close(descriptor)

    def _publish_json(self, path, document):
        data = json.dumps(document, ensure_ascii=False, separators=(',', ':')).encode('utf-8')
        if len(data) > MAX_METADATA_BYTES:
            raise OSError('Poster metadata exceeds size limit')
        temporary = path.parent / ('.' + path.name + '.' + uuid.uuid4().hex + '.tmp')
        try:
            self._write_durable(temporary, data)
            os.replace(temporary, path)
            self._sync(path.parent)
        finally:
            temporary.unlink(missing_ok=True)

    def open(self, key):
        with self._locked(key) as hashed:
            if os.path.lexists(self.root / 'pending' / (hashed + '.json')):
                raise OSError('Poster mirror requires reconciliation before file reads')
            metadata = self._read_metadata(hashed, key)
            try:
                directory = self.root / 'blobs' / hashed
                self._require_directory(directory)
                descriptor = os.open(directory / metadata['blob'], os.O_RDONLY | os.O_NOFOLLOW)
                if os.fstat(descriptor).st_size != metadata['bytes']:
                    os.close(descriptor)
                    raise OSError('Poster content length is invalid')
            except FileNotFoundError as failure:
                raise OSError('Poster store files are unavailable') from failure
            return Image(metadata, descriptor)

    def exists(self, key):
        try:
            with self.open(key) as image:
                image.verify()
                return True
        except FileNotFoundError:
            return False
