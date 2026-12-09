"""Prepare or profile only a uniquely named, private MinIO fixture."""
import datetime as dt
import hashlib
import hmac
import http.client
import json
import os
from pathlib import Path
import re
import sys
import time
import urllib.request


def endpoint():
    value = os.environ['FIXTURE_ENDPOINT']
    if not re.fullmatch(r'fixture-minio-[0-9a-f]{12}:9000', value):
        raise ValueError('Only a run-scoped MinIO fixture endpoint is permitted')
    return value


def profile(duration):
    if not 5 <= duration <= 60:
        raise ValueError('Keep CPU profiling within 5–60 seconds')
    host = endpoint()
    path = '/minio/admin/v3/profile'
    query = 'duration=' + str(duration) + 's&profilerType=cpu'
    now = dt.datetime.now(dt.timezone.utc)
    date, stamp = now.strftime('%Y%m%d'), now.strftime('%Y%m%dT%H%M%SZ')
    empty = hashlib.sha256(b'').hexdigest()
    headers = {'host': host, 'x-amz-content-sha256': empty, 'x-amz-date': stamp}
    signed = ';'.join(sorted(headers))
    canonical_headers = ''.join(key + ':' + headers[key] + '\n' for key in sorted(headers))
    canonical = '\n'.join(['POST', path, query, canonical_headers, signed, empty])
    scope = date + '/us-east-1/s3/aws4_request'
    message = '\n'.join(['AWS4-HMAC-SHA256', stamp, scope, hashlib.sha256(canonical.encode()).hexdigest()])
    key = ('AWS4' + os.environ['FIXTURE_SECRET']).encode()
    for value in (date, 'us-east-1', 's3', 'aws4_request'):
        key = hmac.new(key, value.encode(), hashlib.sha256).digest()
    signature = hmac.new(key, message.encode(), hashlib.sha256).hexdigest()
    headers['authorization'] = 'AWS4-HMAC-SHA256 Credential=' + os.environ['FIXTURE_ACCESS'] + '/' + scope + ', SignedHeaders=' + signed + ', Signature=' + signature
    connection = http.client.HTTPConnection(host, timeout=duration + 30)
    started = time.monotonic()
    try:
        connection.request('POST', path + '?' + query, body=b'', headers=headers)
        response = connection.getresponse()
        if response.status != 200:
            response.read(65536)
            raise RuntimeError('Fixture profile returned HTTP ' + str(response.status))
        data = response.read(8 * 1024 * 1024 + 1)
        if len(data) > 8 * 1024 * 1024:
            raise RuntimeError('Fixture profile exceeds the bounded archive budget')
        Path('/work/profile.zip').write_bytes(data)
        return {'profileBytes': len(data), 'profileSha256': hashlib.sha256(data).hexdigest(),
                'elapsedSeconds': time.monotonic() - started, 'durationSeconds': duration, 'profilerType': 'cpu'}
    finally:
        connection.close()


def prepare():
    from minio import Minio
    from crawler.poster_files import FilePosterStore
    if Path('/poster-copy/.copy-run-id').read_text() != os.environ['COPY_RUN_ID']:
        raise RuntimeError('Verification copy ownership marker differs')
    host = endpoint()
    for attempt in range(100):
        try:
            if urllib.request.urlopen('http://' + host + '/minio/health/ready', timeout=1).status == 200:
                break
        except Exception:
            time.sleep(0.2)
    else:
        raise RuntimeError('Fixture MinIO readiness failed')
    rows = json.loads(Path('/work/samples.json').read_text())
    full_copy = os.environ.get('FIXTURE_FULL_COPY') == 'true'
    max_objects, max_bytes = (30000, 2 * 1024 ** 3) if full_copy else (80, 24 * 1024 * 1024)
    if not 25 <= len(rows) <= max_objects or sum(row['bytes'] for row in rows) > max_bytes:
        raise ValueError('Fixture object or byte budget differs')
    client = Minio(host, secure=False, access_key=os.environ['FIXTURE_ACCESS'], secret_key=os.environ['FIXTURE_SECRET'])
    client.make_bucket('gying')
    store = FilePosterStore('/poster-copy/data')
    total = 0
    for index, row in enumerate(rows):
        with store.open(row['key']) as image:
            image.verify()
            uploaded = client.put_object('gying', row['key'], image.stream, row['bytes'], content_type=row['representation']['contentType'])
        if uploaded.etag != row['representation']['etag']:
            raise RuntimeError('Fixture upload validator differs from the verified original')
        response = client.get_object('gying', row['key'])
        try:
            body = response.read(row['bytes'] + 1)
            if len(body) != row['bytes'] or hashlib.sha256(body).hexdigest() != row['sha256'] or response.headers['Content-Type'] != row['representation']['contentType']:
                raise RuntimeError('Fixture original bytes or MIME differ')
        finally:
            response.close()
            response.release_conn()
        total += row['bytes']
        if (index + 1) % 1000 == 0:
            print(json.dumps({'fixtureCopiedObjects': index + 1, 'fixtureCopiedBytes': total}), flush=True)
    return {'objects': len(rows), 'originalBytes': total, 'originalShaAndMimePassed': True}


if __name__ == '__main__':
    try:
        if sys.argv[1] == 'prepare':
            result = prepare()
        elif sys.argv[1] == 'profile':
            result = profile(int(sys.argv[2]))
        else:
            raise ValueError('Unsupported fixture worker mode')
        Path('/work/' + sys.argv[1] + '-result.json').write_text(json.dumps(result, indent=2) + '\n')
        print(json.dumps(result), flush=True)
    except Exception as failure:
        print(json.dumps({'failureType': type(failure).__name__}), flush=True)
        raise SystemExit(1)
