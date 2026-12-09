"""Fixture-only SQL seeding and paced HTTP workloads; never accepts a production endpoint."""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import hmac
from itertools import chain
import json
import math
import os
from pathlib import Path
import re
import statistics
import threading
import time
from urllib.parse import quote, urlencode
import uuid


KINDS = ('filters', 'card', 'full', 'home', 'search', 'detail', 'natural', 'documents', 'research', 'recommendations')
FIXED_TIME = '2026-12-01 00:00:00'


def catalog_rows(path):
    if not path.is_file() or path.stat().st_size > 128 * 1024 ** 2:
        raise ValueError('Use a bounded catalog file')
    decoder = json.JSONDecoder()
    buffer = ''
    state = 'open'
    with path.open(encoding='utf-8') as stream:
        while True:
            buffer = buffer.lstrip()
            if not buffer:
                buffer = stream.read(65536)
                if not buffer:
                    if state == 'tail':
                        return
                    raise ValueError('Catalog JSON array is incomplete')
                continue
            if state == 'tail':
                raise ValueError('Catalog JSON array has trailing data')
            if state == 'open':
                if buffer[0] != '[':
                    raise ValueError('Catalog must be an array of objects')
                buffer, state = buffer[1:], 'first'
                continue
            if state == 'separator':
                if buffer[0] == ']':
                    buffer, state = buffer[1:], 'tail'
                elif buffer[0] == ',':
                    buffer, state = buffer[1:], 'row'
                else:
                    raise ValueError('Catalog row separator is invalid')
                continue
            if state == 'first' and buffer[0] == ']':
                buffer, state = buffer[1:], 'tail'
                continue
            try:
                row, end = decoder.raw_decode(buffer)
            except json.JSONDecodeError:
                if len(buffer) >= 2 * 1024 ** 2:
                    raise ValueError('Catalog row exceeds its parsing budget') from None
                extra = stream.read(65536)
                if not extra:
                    raise ValueError('Catalog row is invalid or incomplete') from None
                buffer += extra
                continue
            if not isinstance(row, dict) or end > 2 * 1024 ** 2:
                raise ValueError('Catalog row is not a bounded object')
            buffer, state = buffer[end:], 'separator'
            yield row


def context(path):
    value = json.loads(path.read_text(encoding='utf-8'))
    run_id = value['runId']
    if (os.environ.get('GYING_HEAP_FIXTURE') != 'internal-network-mysql'
            or not re.fullmatch('[0-9a-f]{12}', run_id)
            or value['database'] != 'heap_fixture_' + run_id
            or value.get('apiHost') != 'heap-backend-' + run_id):
        raise ValueError('Only an explicitly marked isolated fixture is permitted')
    return value


def connection(value, root=False):
    import pymysql
    database = pymysql.connect(host='heap-mysql-' + value['runId'], port=3306, database=value['database'],
                               user='root' if root else 'heap_app', password='' if root else value['dbPassword'],
                               charset='utf8mb4', autocommit=False, cursorclass=pymysql.cursors.DictCursor)
    with database.cursor() as cursor:
        cursor.execute('SELECT run_id FROM __gying_heap_fixture')
        if cursor.fetchall() != [{'run_id': value['runId']}]:
            database.close()
            raise RuntimeError('SQL fixture marker differs; refusing any mutation')
    return database


def jwt(value, user_id):
    stamp = value['jwtIssuedAt']
    claims = {'id': user_id, 'role': 'ADMIN' if user_id == 1 else 'USER', 'sub': 'heap-user-' + str(user_id),
              'jti': str(uuid.uuid5(uuid.NAMESPACE_DNS, value['runId'] + ':' + str(user_id))),
              'iat': stamp, 'exp': stamp + 21600}
    encode = lambda item: base64.urlsafe_b64encode(json.dumps(item, separators=(',', ':')).encode()).rstrip(b'=')
    payload = encode({'alg': 'HS256', 'typ': 'JWT'}) + b'.' + encode(claims)
    signature = hmac.new(value['jwtSecret'].encode(), payload, hashlib.sha256).digest()
    return (payload + b'.' + base64.urlsafe_b64encode(signature).rstrip(b'=')).decode(), claims['jti']


def seed(value, schema_path, catalog_path):
    from minio import Minio
    schema = json.loads(schema_path.read_text(encoding='utf-8'))
    rows = catalog_rows(catalog_path)
    first = next(rows, None)
    if first is None:
        raise ValueError('Use the complete frozen public catalog')
    row_count, resource_count = 0, 0
    seen = set()
    database = connection(value, True)
    try:
        with database.cursor() as cursor:
            cursor.execute('SET SESSION sql_mode=%s', (schema['sqlMode'],))
            cursor.execute('SET FOREIGN_KEY_CHECKS=0')
            for table in schema['tables']:
                if not re.fullmatch('[A-Za-z0-9_]+', table['name']) or not table['ddl'].startswith('CREATE TABLE '):
                    raise ValueError('Only observed table definitions are permitted')
                cursor.execute(table['ddl'])
            cursor.execute('SHOW COLUMNS FROM movie_metadata')
            columns = {row['Field'] for row in cursor.fetchall()}
            fields = sorted((set(first) - {'resources', 'heat'}) & columns)
            fields += [name for name in ('created_at', 'updated_at', 'status') if name in columns and name not in fields]
            if 'tmdb_popularity' in columns:
                fields.append('tmdb_popularity')
            sql = 'INSERT INTO movie_metadata (' + ','.join('`' + name + '`' for name in fields) + ') VALUES (' + ','.join(['%s'] * len(fields)) + ')'
            resource_sql = ('INSERT INTO resource_link (movie_id,name,type,provider,url,url_hash,audit_status,status,link_status,created_at,updated_at) '
                            'VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)')
            batch, resources = [], []
            for row in chain((first,), rows):
                if set(row) != set(first) or row['id'] in seen or not re.fullmatch('[A-Za-z0-9_-]{1,64}', row['id']):
                    raise ValueError('Catalog identity or fields differ')
                seen.add(row['id'])
                row_count += 1
                if row_count > 18324:
                    raise ValueError('Catalog exceeds the frozen row count')
                record = dict(row, created_at=FIXED_TIME, updated_at=FIXED_TIME, status='ACTIVE', tmdb_popularity=row.get('heat', 0))
                batch.append(tuple(json.dumps(record[field], ensure_ascii=False) if isinstance(record.get(field), (list, dict)) else record.get(field) for field in fields))
                if len(batch) == 250:
                    cursor.executemany(sql, batch)
                    batch.clear()
                count = row.get('resources', 0)
                if type(count) is not int or not 0 <= count <= 200:
                    raise ValueError('Frozen resource count is invalid')
                resource_count += count
                for index in range(count):
                    url = 'https://fixture.invalid/' + quote(row['id']) + '/' + str(index)
                    resources.append((row['id'], 'fixture-resource', 'DISK', 'QUARK', url, hashlib.sha256(url.encode()).hexdigest(), 1, 'ACTIVE', 'NORMAL', FIXED_TIME, FIXED_TIME))
                    if len(resources) == 250:
                        cursor.executemany(resource_sql, resources)
                        resources.clear()
            if row_count != 18324 or resource_count != 28347:
                raise ValueError('Frozen catalog or resource count differs')
            if batch:
                cursor.executemany(sql, batch)
            if resources:
                cursor.executemany(resource_sql, resources)
            cursor.execute('SHOW COLUMNS FROM sys_user')
            user_columns = {row['Field'] for row in cursor.fetchall()}
            for user_id in range(1, 513):
                user = {'id': user_id, 'username': 'heap-user-' + str(user_id), 'nickname': 'fixture',
                        'password': 'fixture-account-no-password-login', 'email': 'heap-' + str(user_id) + '@fixture.invalid',
                        'role': 'ADMIN' if user_id == 1 else 'USER', 'enabled': 1, 'created_at': FIXED_TIME, 'updated_at': FIXED_TIME}
                selected = sorted(set(user) & user_columns)
                cursor.execute('INSERT INTO sys_user (' + ','.join('`' + field + '`' for field in selected) + ') VALUES (' + ','.join(['%s'] * len(selected)) + ')',
                               tuple(user[field] for field in selected))
                token, identifier = jwt(value, user_id)
                cursor.execute("INSERT INTO login_device (user_id,jti,device_name,ip_address,user_agent,login_at,last_seen_at,expires_at) VALUES (%s,%s,'fixture','127.0.0.1','heap-fixture',NOW(),NOW(),DATE_ADD(NOW(),INTERVAL 6 HOUR))", (user_id, identifier))
            for trigger in schema['triggers']:
                if not trigger['ddl'].startswith('CREATE TRIGGER '):
                    raise ValueError('Only observed trigger definitions are permitted')
                cursor.execute(trigger['ddl'])
            cursor.execute('SET FOREIGN_KEY_CHECKS=1')
            cursor.execute('SELECT COUNT(*) AS total FROM movie_metadata')
            if cursor.fetchone()['total'] != row_count:
                raise RuntimeError('Not all public catalog rows were seeded')
            cursor.execute('SELECT VERSION() AS version')
            version = cursor.fetchone()['version']
        database.commit()
        minio = Minio('heap-minio-' + value['runId'] + ':9000', access_key=value['minioIdentity'], secret_key=value['minioSecret'], secure=False)
        if not minio.bucket_exists('heap-posters'):
            minio.make_bucket('heap-posters')
        return {'rows': row_count, 'resources': resource_count, 'users': 512, 'tables': len(schema['tables']), 'triggers': len(schema['triggers']),
                'mysqlVersion': version, 'fixtureMinioReady': True, 'streamed': True, 'batchRowsMaximum': 250, 'frozenHeatPreserved': True}
    finally:
        database.close()


def canonical(value):
    if isinstance(value, dict):
        return {key: canonical(item) for key, item in value.items() if key not in ('queriedAt', 'indexGeneration')}
    if isinstance(value, list):
        return [canonical(item) for item in value]
    return value


class Client:
    def __init__(self, value):
        self.value = value
        self.next = time.monotonic()
        self.lock = threading.Lock()
        self.local = threading.local()
        self.bridge_time = 0.0
        self.bridge_lock = threading.Lock()
        self.rate = min(16, value['globalRate'] / 75)

    def request(self, path, method='GET', body=None, user=1, authorization=True, bridge=False):
        import requests
        with self.lock:
            reserved = max(self.next, time.monotonic())
            self.next = reserved + 1 / self.rate
        time.sleep(max(0, reserved - time.monotonic()))
        if not bridge and path != '/api/internal/ai/heartbeat':
            with self.bridge_lock:
                if time.monotonic() - self.bridge_time >= 8:
                    result = self.request('/api/internal/ai/heartbeat', 'POST', user=1, authorization=False, bridge=True)
                    if result[0] != 200:
                        raise RuntimeError('Synthetic AI bridge heartbeat failed')
                    self.bridge_time = time.monotonic()
        if not hasattr(self.local, 'session'):
            self.local.session = requests.Session()
            self.local.session.trust_env = False
        headers = {'X-Forwarded-For': '10.' + str(user // 65536) + '.' + str((user // 256) % 256) + '.' + str(user % 256)}
        if authorization:
            headers['Authorization'] = 'Bearer ' + jwt(self.value, user)[0]
        if bridge:
            headers['X-AI-Bridge-Token'] = self.value['bridgeSecret']
        started = time.perf_counter()
        response = self.local.session.request(method, 'http://' + self.value['apiHost'] + ':8080' + path, json=body, headers=headers, timeout=30, allow_redirects=False)
        duration = (time.perf_counter() - started) * 1000
        if len(response.content) > 2 * 1024 * 1024:
            raise RuntimeError('Fixture HTTP response exceeds its budget')
        return response.status_code, response.json(), duration, len(response.content), response.headers.get('Cache-Control')


def specification(kind, index, ids):
    category = ('', 'mv', 'tv', 'ac')[index % 4]
    query = ('太空', '星际穿越', '时间循环', '一家人', '悬疑', '动画', '纪录片', '高分科幻电影')[index % 8]
    if kind == 'filters':
        return '/api/movies/filters?' + urlencode({'category': category}), 'GET', None, False
    if kind in ('card', 'full'):
        return '/api/movies/list?' + urlencode({'page': index % 4 + 1, 'size': 30, 'category': category, 'view': kind}), 'GET', None, False
    if kind == 'home':
        return '/api/movies/home', 'GET', None, False
    if kind == 'search':
        return '/api/movies/list?' + urlencode({'keyword': query, 'size': 30, 'view': 'card'}), 'GET', None, False
    if kind == 'detail':
        return '/api/movies/' + quote(ids[index % min(48, len(ids))]), 'GET', None, False
    if kind == 'natural':
        return '/api/ai/natural-search?' + urlencode({'query': query}), 'GET', None, False
    if kind == 'documents':
        return '/api/internal/ai/catalog/documents?' + urlencode({'page': index % 184 + 1, 'size': 100}), 'GET', None, True
    if kind == 'research':
        return '/api/internal/ai/catalog/query', 'POST', {'plan': {'intent': 'search', 'semanticText': query, 'limit': 20}}, True
    if kind == 'recommendations':
        return '/api/ai/recommendations', 'GET', None, False
    raise ValueError('Unknown workload')


def workload(value, kind, samples, concurrency, ids):
    client = Client(value)
    def request(index):
        path, method, body, bridge = specification(kind, index, ids)
        status, data, millis, length, cache = client.request(path, method, body, user=index % 512 + 1, bridge=bridge)
        if status != 200 or cache != 'no-store':
            raise RuntimeError('Fixture request failed: case=' + kind + ', status=' + str(status))
        if kind == 'documents' and (data.get('total') != 18324 or len(data.get('documents', [])) != (24 if index % 184 == 183 else 100)):
            raise RuntimeError('Research document projection lost rows')
        encoded = json.dumps(canonical(data), ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode()
        return millis, length, hashlib.sha256(encoded).hexdigest()
    started = time.monotonic()
    with ThreadPoolExecutor(max_workers=concurrency) as executor:
        results = list(executor.map(request, range(samples)))
    timings = sorted(item[0] for item in results)
    return {'case': kind, 'samples': samples, 'concurrency': concurrency, 'pacedRps': client.rate,
            'elapsedSeconds': time.monotonic() - started, 'medianMs': statistics.median(timings),
            'p95Ms': timings[math.ceil(len(timings) * .95) - 1], 'p99Ms': timings[math.ceil(len(timings) * .99) - 1],
            'latenciesMs': timings,
            'responseBytes': sum(item[1] for item in results), 'digest': hashlib.sha256(''.join(item[2] for item in results).encode()).hexdigest(),
            'successful': samples, 'failures': 0}


def contracts(value):
    client = Client(value)
    def required(path, method='GET', body=None, status=200, **options):
        actual, data, *_ = client.request(path, method, body, **options)
        if actual != status:
            raise RuntimeError('Fixture contract status differs: ' + path + ' status=' + str(actual))
        return data
    required('/api/ai/status', authorization=False, status=401)
    required('/api/internal/ai/catalog/documents', bridge=False, status=401)
    required('/api/internal/ai/heartbeat', 'POST', bridge=True)
    request = {'message': '联网分析科幻主题 heap-fixture-private-' + value['runId'], 'requestKey': value['runId'] + '-' + uuid.uuid4().hex[:8]}
    first = required('/api/ai/query', 'POST', request, status=202)
    duplicate = required('/api/ai/query', 'POST', request, status=202)
    if first['jobId'] != duplicate['jobId']:
        raise RuntimeError('Idempotent submit created a second job')
    claim = required('/api/internal/ai/claim', 'POST', {'leaseProtocol': 1}, bridge=True)
    if claim['jobId'] != first['jobId'] or claim['attempt'] != 1:
        raise RuntimeError('Lease claim differs')
    required('/api/ai/jobs/' + first['jobId'], user=2, status=404)
    required('/api/internal/ai/jobs/' + first['jobId'] + '/renew', 'POST', {'lease': 'wrong-fixture-lease'}, bridge=True, status=409)
    required('/api/internal/ai/jobs/' + first['jobId'] + '/renew', 'POST', {'lease': claim['lease']}, bridge=True)
    catalog = required('/api/internal/ai/catalog/query', 'POST', {'plan': {'intent': 'search', 'semanticText': '科幻', 'limit': 20}}, bridge=True)
    receipt = {'lease': claim['lease'], 'result': {'scope': 'gying', 'answer': 'heap-fixture-answer',
               'trace': [{'kind': 'tool', 'name': 'queryCatalog', 'status': 'success', 'result': {'ok': True, 'data': catalog}}]}}
    required('/api/internal/ai/jobs/' + first['jobId'], 'POST', receipt, bridge=True)
    required('/api/internal/ai/jobs/' + first['jobId'], 'POST', receipt, bridge=True)
    saved = required('/api/ai/jobs/' + first['jobId'])
    if saved['status'] != 'SUCCEEDED':
        raise RuntimeError('Encrypted receipt was not completed')
    pending = required('/api/ai/query', 'POST', {'message': request['message'], 'requestKey': value['runId'] + '-' + uuid.uuid4().hex[:8]}, user=2, status=202)
    cancelled = required('/api/ai/jobs/' + pending['jobId'], 'DELETE', user=2)
    if cancelled['status'] != 'FAILED' or cancelled.get('message') != '问答已取消':
        raise RuntimeError('Queued cancellation differs')
    with ThreadPoolExecutor(max_workers=1) as executor:
        waiting = executor.submit(client.request, '/api/internal/ai/poll', 'POST', {'appliedVersion': 0}, bridge=True)
        time.sleep(.4)
        if waiting.done():
            actual, data, *_ = waiting.result()
            if actual != 200 or 'settings' not in data:
                raise RuntimeError('Bridge settings acknowledgement failed')
            waiting = executor.submit(client.request, '/api/internal/ai/poll', 'POST', {'appliedVersion': data['settings']['version']}, bridge=True)
            time.sleep(.4)
        started = time.monotonic()
        submitted = required('/api/ai/query', 'POST', {'message': request['message'], 'requestKey': value['runId'] + '-' + uuid.uuid4().hex[:8]}, user=3, status=202)
        actual, wake, *_ = waiting.result(timeout=20)
        if actual != 200 or wake.get('jobId') != submitted['jobId'] or time.monotonic() - started > 2:
            raise RuntimeError('A queued task did not wake the long poll promptly')
        required('/api/internal/ai/jobs/' + submitted['jobId'], 'POST', {'lease': wake['lease'], 'result': receipt['result']}, bridge=True)
    return {'idempotentSubmit': True, 'userIsolation': True, 'renewal': True, 'staleLeaseRejected': True,
            'duplicateReceipt': True, 'cancellation': True, 'pollWake': True, 'persistedJobId': first['jobId']}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--context', type=Path, required=True)
    parser.add_argument('--catalog', type=Path, required=True)
    parser.add_argument('--schema', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--action', choices=('seed', 'ready', 'warm', 'load', 'contracts', 'restore'), required=True)
    parser.add_argument('--case', choices=KINDS)
    parser.add_argument('--samples', type=int, default=1000)
    parser.add_argument('--concurrency', type=int, default=4)
    parser.add_argument('--job')
    args = parser.parse_args()
    value = context(args.context)
    if not 1 <= args.samples <= 1000 or not 1 <= args.concurrency <= 4:
        parser.error('Bounded workload required')
    if args.action == 'seed':
        result = seed(value, args.schema, args.catalog)
    elif args.action == 'ready':
        client = Client(value)
        for attempt in range(120):
            try:
                status, data, *_ = client.request('/api/movies/list?size=1&view=card')
                if status == 200 and data.get('total') == 18324:
                    break
            except Exception:
                pass
            time.sleep(1)
        else:
            raise RuntimeError('The complete backend did not become ready')
        result = {'ready': True, 'rows': data['total']}
    elif args.action == 'contracts':
        result = contracts(value)
    elif args.action == 'restore':
        status, data, *_ = Client(value).request('/api/ai/jobs/' + args.job)
        if status != 200 or data.get('status') != 'SUCCEEDED':
            raise RuntimeError('Encrypted receipt did not survive backend restart')
        result = {'restartRecovery': True}
    else:
        ids = [row['id'] for row in catalog_rows(args.catalog)]
        if args.action == 'warm':
            result = {'cases': [workload(value, kind, 184 if kind == 'documents' else 32, 1, ids) for kind in KINDS]}
        else:
            result = workload(value, args.case, args.samples, args.concurrency, ids)
    args.output.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print(json.dumps({'action': args.action, 'complete': True}), flush=True)


if __name__ == '__main__':
    main()
