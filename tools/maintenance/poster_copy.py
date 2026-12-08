#!/usr/bin/env python3
"""Read public MinIO images into a new labelled verification volume; defaults to plan-only."""
import argparse
import datetime as dt
import hashlib
import hmac
import http.client
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import urllib.parse
import uuid
import xml.etree.ElementTree as ET


KIND = 'poster-verification-copy'
PUBLIC_KEY = re.compile(r'^(?:mv|tv|ac|tmdb|manual)/[a-z0-9_./-]+\.(?:avif|webp|jpg|jpeg|png|gif)$', re.IGNORECASE)


def run(arguments, timeout=60):
    result = subprocess.run(arguments, capture_output=True, text=True, encoding='utf-8', timeout=timeout)
    if result.returncode:
        raise RuntimeError('Command failed: ' + arguments[0])
    return result.stdout.strip()


def inspect(identifier):
    return json.loads(run(['docker', 'inspect', identifier]))[0]


def owned_container(identifier, run_id):
    facts = inspect(identifier)
    if facts['Id'] != identifier or facts['Config']['Labels'].get('com.gying.fixture') != KIND or facts['Config']['Labels'].get('com.gying.fixture.run') != run_id:
        raise RuntimeError('Verification container ownership mismatch')
    return facts


class SourceReader:
    def __init__(self):
        self.facts = inspect('minio-server')
        if not self.facts['State']['Running']:
            raise RuntimeError('Source MinIO is not running')
        if not any(port['HostPort'] == '9000' for port in self.facts['HostConfig']['PortBindings'].get('9000/tcp', [])):
            raise RuntimeError('Source MinIO port is not the expected local port')
        environment = dict(item.split('=', 1) for item in self.facts['Config']['Env'])
        self.access = environment.get('MINIO_ROOT_USER') or environment.get('MINIO_ACCESS_KEY')
        self.secret = environment.get('MINIO_ROOT_PASSWORD') or environment.get('MINIO_SECRET_KEY')
        self.region = environment.get('MINIO_REGION_NAME', 'us-east-1')
        environment.clear()
        if not self.access or not self.secret:
            raise RuntimeError('Existing source operator credentials are unavailable')
        self.connection = http.client.HTTPConnection('127.0.0.1', 9000, timeout=180)

    def get(self, key=None, parameters=None):
        if key is not None and (not PUBLIC_KEY.fullmatch(key) or any(part in ('.', '..') for part in key.split('/'))):
            raise ValueError('Only the existing public image namespaces may be read')
        path = '/gying' if key is None else '/gying/' + urllib.parse.quote(key, safe='/-_.~')
        quote = lambda value: urllib.parse.quote(str(value), safe='-_.~')
        query = '&'.join(quote(name) + '=' + quote(value) for name, value in sorted((parameters or {}).items()))
        now = dt.datetime.now(dt.timezone.utc)
        date = now.strftime('%Y%m%d')
        stamp = now.strftime('%Y%m%dT%H%M%SZ')
        empty_hash = hashlib.sha256(b'').hexdigest()
        headers = {'host': '127.0.0.1:9000', 'x-amz-content-sha256': empty_hash, 'x-amz-date': stamp}
        canonical_headers = ''.join(name + ':' + headers[name] + '\n' for name in sorted(headers))
        signed = ';'.join(sorted(headers))
        canonical = '\n'.join(['GET', path, query, canonical_headers, signed, empty_hash])
        scope = date + '/' + self.region + '/s3/aws4_request'
        text = '\n'.join(['AWS4-HMAC-SHA256', stamp, scope, hashlib.sha256(canonical.encode()).hexdigest()])
        signing_key = ('AWS4' + self.secret).encode()
        for value in (date, self.region, 's3', 'aws4_request'):
            signing_key = hmac.new(signing_key, value.encode(), hashlib.sha256).digest()
        signature = hmac.new(signing_key, text.encode(), hashlib.sha256).hexdigest()
        headers['authorization'] = 'AWS4-HMAC-SHA256 Credential=' + self.access + '/' + scope + ', SignedHeaders=' + signed + ', Signature=' + signature
        self.connection.request('GET', path + ('?' + query if query else ''), headers=headers)
        response = self.connection.getresponse()
        if response.status != 200:
            response.read(65536)
            self.connection.close()
            raise RuntimeError('Source read returned HTTP ' + str(response.status))
        return response

    def inventory(self, max_objects, max_bytes):
        rows = []
        total = 0
        cursor = None
        while True:
            parameters = {'list-type': '2', 'max-keys': '1000', 'encoding-type': 'url'}
            if cursor:
                parameters['continuation-token'] = cursor
            response = self.get(parameters=parameters)
            data = response.read(8 * 1024 * 1024 + 1)
            response.close()
            if len(data) > 8 * 1024 * 1024:
                raise RuntimeError('Source listing exceeds response budget')
            document = ET.fromstring(data)
            namespace = document.tag.split('}', 1)[0] + '}' if document.tag.startswith('{') else ''
            for item in document.findall(namespace + 'Contents'):
                key = urllib.parse.unquote(item.findtext(namespace + 'Key'))
                if not PUBLIC_KEY.fullmatch(key):
                    raise RuntimeError('Bucket contains a key outside the reviewed image namespaces')
                length = int(item.findtext(namespace + 'Size'))
                total += length
                rows.append({'key': key, 'bytes': length, 'etag': item.findtext(namespace + 'ETag'),
                             'modified': item.findtext(namespace + 'LastModified')})
                if len(rows) > max_objects or total > max_bytes:
                    raise RuntimeError('Source inventory exceeds the explicit verification-copy budget')
            print(json.dumps({'listingObjects': len(rows), 'listingBytes': total}), flush=True)
            if document.findtext(namespace + 'IsTruncated') != 'true':
                return sorted(rows, key=lambda row: row['key'])
            cursor = document.findtext(namespace + 'NextContinuationToken')
            if not cursor:
                raise RuntimeError('Truncated source listing has no continuation token')

    def stable(self):
        current = inspect('minio-server')
        return current['Id'] == self.facts['Id'] and current['Image'] == self.facts['Image'] and current['State']['StartedAt'] == self.facts['State']['StartedAt']

    def close(self):
        self.connection.close()
        self.access = None
        self.secret = None


class LimitedInput:
    def __init__(self, stream, length):
        self.stream = stream
        self.remaining = length

    def read(self, length=65536):
        if not self.remaining:
            return b''
        data = self.stream.read(min(length, self.remaining))
        if not data:
            raise OSError('Source transfer ended before declared length')
        self.remaining -= len(data)
        return data

    def close(self):
        pass


def worker():
    if os.name != 'posix' or not re.fullmatch('[0-9a-f]{12}', os.getenv('POSTER_COPY_RUN_ID', '')):
        raise RuntimeError('Owned Linux verification volume is required')
    if Path('/poster-copy/.copy-run-id').read_text() != os.environ['POSTER_COPY_RUN_ID']:
        raise RuntimeError('Verification volume ownership marker does not match')
    from crawler.poster_files import FilePosterStore, Source
    store = FilePosterStore('/poster-copy/data')
    capacity = os.statvfs('/poster-copy')
    print(json.dumps({'ready': True, 'availableBytes': capacity.f_bavail * capacity.f_frsize}), flush=True)
    while True:
        line = sys.stdin.buffer.readline(32769)
        if not line:
            return
        if len(line) > 32768:
            raise RuntimeError('Verification transfer header exceeds limit')
        command = json.loads(line)
        if command.get('finish'):
            allocated = store.root.stat().st_blocks * 512
            for directory, folders, files in os.walk(store.root, followlinks=False):
                for name in [*folders, *files]:
                    allocated += (Path(directory) / name).lstat().st_blocks * 512
            print(json.dumps({'finished': True, 'guestAllocatedBytes': allocated}), flush=True)
            return
        length = command['bytes']
        if type(length) is not int or not 0 <= length <= 64 * 1024 * 1024:
            raise RuntimeError('Verification object exceeds per-object transfer budget')
        source = LimitedInput(sys.stdin.buffer, length)
        try:
            metadata = store.import_from(command['key'], lambda: Source(source, length, command['representation']))
            with store.open(command['key']) as image:
                image.verify()
                for name in ('contentType', 'etag', 'modifiedMillis', 'headers'):
                    if image.metadata[name] != command['representation'][name]:
                        raise OSError('Original object metadata and verified copy do not match')
            result = {'ok': True, 'sha256': metadata['sha256'], 'bytes': metadata['bytes']}
        except Exception as failure:
            result = {'ok': False, 'failureType': type(failure).__name__}
        while source.remaining:
            source.read()
        print(json.dumps(result), flush=True)


def save(path, document):
    path.write_text(json.dumps(document, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def prepare_copy(arguments):
    from email.utils import parsedate_to_datetime
    repo = Path(run(['git', 'rev-parse', '--show-toplevel'])).resolve()
    source = SourceReader()
    run_id = uuid.uuid4().hex[:12]
    output = arguments.output.resolve()
    if output.exists():
        raise FileExistsError('Choose a new verification output directory')
    output.mkdir(parents=True)
    report = {'runId': run_id, 'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'sourceReadOnly': True,
              'productionChanged': False, 'cutoverApproved': False, 'complete': False, 'copiedObjects': 0, 'copiedBytes': 0}
    containers = []
    process = None
    try:
        rows = source.inventory(arguments.max_objects, arguments.max_bytes)
        save(output / 'source-before.json', rows)
        report.update({'sourceImage': source.facts['Image'], 'sourceObjects': len(rows), 'sourceBytes': sum(row['bytes'] for row in rows),
                       'mode': 'execute-verification-copy' if arguments.execute else 'plan-only'})
        print(json.dumps({name: report[name] for name in ('mode', 'sourceObjects', 'sourceBytes', 'sourceReadOnly')}), flush=True)
        if not arguments.execute:
            return
        image = run(['docker', 'image', 'inspect', 'python:3.12-slim', '--format', '{{.Id}}'])
        staging = output / 'worker'
        (staging / 'crawler').mkdir(parents=True)
        for original, destination in [(repo / 'crawler/poster_files.py', staging / 'crawler/poster_files.py'),
                                      (repo / 'tools/maintenance/poster_copy.py', staging / 'poster_copy.py')]:
            shutil.copyfile(original, destination)
        report['workerSourceSha256'] = {str(path.relative_to(staging)): hashlib.sha256(path.read_bytes()).hexdigest()
                                       for path in staging.rglob('*.py')}
        volume = KIND + '-' + run_id
        if subprocess.run(['docker', 'volume', 'inspect', volume], capture_output=True).returncode == 0:
            raise RuntimeError('Verification volume must be newly created')
        run(['docker', 'volume', 'create', '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id, volume])
        facts = json.loads(run(['docker', 'volume', 'inspect', volume]))[0]
        if facts['Labels'].get('com.gying.fixture.run') != run_id:
            raise RuntimeError('Fresh verification volume ownership mismatch')
        report['verificationVolume'] = volume
        common = ['--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id,
                  '--pull', 'never', '--network', 'none', '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
                  '--memory', '256m', '--cpus', '1', '--pids-limit', '64', '--mount', 'type=volume,source=' + volume + ',target=/poster-copy']
        initialize = ('import os; from pathlib import Path; marker=Path("/poster-copy/.copy-run-id"); '
                      'marker.write_text("' + run_id + '"); os.chmod(marker,0o600); os.chown(marker,10001,10001); '
                      'os.chown("/poster-copy",10001,10001); os.chmod("/poster-copy",0o700)')
        initializer = run(['docker', 'create', *common, '--user', '0:0', '--cap-add', 'CHOWN', '--cap-add', 'FOWNER', image, 'python', '-c', initialize])
        containers.append(initializer)
        owned_container(initializer, run_id)
        run(['docker', 'start', initializer])
        if run(['docker', 'wait', initializer]) != '0':
            raise RuntimeError('Verification volume initialization failed')
        receiver = run(['docker', 'create', '-i', *common, '--user', '10001:10001',
                        '--mount', 'type=bind,source=' + str(staging) + ',target=/workspace,readonly',
                        '--workdir', '/workspace', '--env', 'PYTHONDONTWRITEBYTECODE=1', '--env', 'POSTER_COPY_RUN_ID=' + run_id,
                        image, 'python', '/workspace/poster_copy.py', '--worker'])
        containers.append(receiver)
        owned_container(receiver, run_id)
        process = subprocess.Popen(['docker', 'start', '-ai', receiver], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=(output / 'worker.log').open('wb'))
        ready = json.loads(process.stdout.readline())
        if ready.get('ready') is not True:
            raise RuntimeError('Verification receiver did not become ready')
        if ready['availableBytes'] < report['sourceBytes'] + len(rows) * 32768 + 128 * 1024 * 1024:
            raise RuntimeError('Existing native filesystem cannot fit the verification copy and metadata reserve')
        report['nativeAvailableBytesBeforeCopy'] = ready['availableBytes']
        report['receiverContainer'] = receiver
        manifest = []
        header_names = set()
        started = time.monotonic()
        for row in rows:
            response = source.get(row['key'])
            headers = dict(response.getheaders())
            lower = {name.lower(): value for name, value in headers.items()}
            if int(lower.get('x-amz-tagging-count', '0')) or any(name in lower for name in ('x-amz-server-side-encryption', 'x-amz-object-lock-mode')):
                raise RuntimeError('Object has unhandled tag, encryption or lock semantics; retain MinIO')
            length = int(lower['content-length'])
            if length > 64 * 1024 * 1024 or report['copiedBytes'] + length > arguments.max_bytes:
                raise RuntimeError('Object transfer exceeds the explicit budget')
            selected = {name: value for name, value in headers.items() if name.lower().startswith('x-amz-meta-') or name.lower() in
                        ('cache-control', 'content-disposition', 'content-encoding', 'content-language', 'expires')}
            representation = {'contentType': lower['content-type'], 'etag': lower['etag'].removeprefix('"').removesuffix('"'),
                              'modifiedMillis': int(parsedate_to_datetime(lower['last-modified']).timestamp() * 1000), 'headers': selected}
            command = {'key': row['key'], 'bytes': length, 'representation': representation}
            process.stdin.write(json.dumps(command, ensure_ascii=False).encode('utf-8') + b'\n')
            digest = hashlib.sha256()
            copied = 0
            while chunk := response.read(65536):
                digest.update(chunk)
                copied += len(chunk)
                process.stdin.write(chunk)
            response.close()
            process.stdin.flush()
            acknowledged = json.loads(process.stdout.readline())
            if acknowledged.get('ok') is not True or acknowledged['bytes'] != length or copied != length or acknowledged['sha256'] != digest.hexdigest():
                raise RuntimeError('Original bytes and verified file copy do not match')
            manifest.append(dict(command, sha256=digest.hexdigest()))
            header_names.update(lower)
            report['copiedObjects'] += 1
            report['copiedBytes'] += length
            if report['copiedObjects'] % 200 == 0:
                report['elapsedSeconds'] = round(time.monotonic() - started, 3)
                save(output / 'progress.json', report)
                print(json.dumps({name: report[name] for name in ('copiedObjects', 'copiedBytes', 'elapsedSeconds')}), flush=True)
        save(output / 'object-manifest.json', manifest)
        after = source.inventory(arguments.max_objects, arguments.max_bytes)
        save(output / 'source-after.json', after)
        report['sourceListingUnchanged'] = rows == after
        report['sourceRuntimeUnchanged'] = source.stable()
        report['responseHeaderNames'] = sorted(header_names)
        report['complete'] = report['sourceListingUnchanged'] and report['sourceRuntimeUnchanged']
        report['limitations'] = ['Verification copy only; no production reads or writes are switched',
                                 'Stable listings do not prove there were no same-second metadata-only rewrites',
                                 'A fresh reconciliation and writer barrier are still required before any cutover',
                                 'Original MinIO objects and this labelled verification volume are retained; nothing is pruned']
        process.stdin.write(b'{"finish":true}\n')
        process.stdin.flush()
        finished = json.loads(process.stdout.readline())
        if finished.get('finished') is not True:
            raise RuntimeError('Verification receiver did not finish normally')
        report['guestAllocatedBytes'] = finished['guestAllocatedBytes']
        process.stdin.close()
        if process.wait(timeout=30):
            raise RuntimeError('Verification receiver exited with an error')
    except Exception as failure:
        report['failureType'] = type(failure).__name__
        raise
    finally:
        if process is not None and process.poll() is None and process.stdin is not None:
            process.stdin.close()
        for identifier in reversed(containers):
            facts = owned_container(identifier, run_id)
            if facts['State']['Running']:
                run(['docker', 'stop', '--time', '5', identifier])
            run(['docker', 'rm', identifier])
        source.close()
        report['finishedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        save(output / 'result.json', report)
        print(json.dumps({'output': str(output / 'result.json'), 'complete': report['complete'],
                          'copiedObjects': report['copiedObjects'], 'copiedBytes': report['copiedBytes'],
                          'verificationVolumeRetained': report.get('verificationVolume'), 'productionChanged': False}), flush=True)
    if arguments.execute and not report['complete']:
        raise SystemExit(1)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--execute', action='store_true')
    parser.add_argument('--worker', action='store_true', help=argparse.SUPPRESS)
    parser.add_argument('--output', type=Path)
    parser.add_argument('--max-objects', type=int, default=30000)
    parser.add_argument('--max-bytes', type=int, default=2 * 1024 * 1024 * 1024)
    arguments = parser.parse_args()
    if not 1 <= arguments.max_objects <= 30000 or not 1 <= arguments.max_bytes <= 2 * 1024 * 1024 * 1024:
        parser.error('Verification copy budget must be at most 30,000 objects and 2 GiB')
    if arguments.worker:
        worker()
    elif arguments.output is None:
        parser.error('--output is required')
    else:
        prepare_copy(arguments)


if __name__ == '__main__':
    main()
