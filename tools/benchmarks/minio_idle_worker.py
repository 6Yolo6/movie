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
from decimal import Decimal, InvalidOperation


SCANNER_METRICS = {
    'bucketsStarted': 'minio_scanner_bucket_scans_started',
    'bucketsFinished': 'minio_scanner_bucket_scans_finished',
    'directories': 'minio_scanner_directories_scanned',
    'objects': 'minio_scanner_objects_scanned',
    'versions': 'minio_scanner_versions_scanned',
}
SCANNER_READY = False


class ScannerMetricError(ValueError):
    def __init__(self, diagnostics):
        super().__init__('Owned fixture scanner metric contract failed')
        self.diagnostics = diagnostics


def endpoint():
    value = os.environ['FIXTURE_ENDPOINT']
    if not re.fullmatch(r'fixture-minio-[0-9a-f]{12}:9000', value):
        raise ValueError('Only a run-scoped MinIO fixture endpoint is permitted')
    return value


def parse_scanner_metrics(text, require_all=True, names=None):
    result = {}
    scanner_names = []
    reverse = {value: key for key, value in (names or SCANNER_METRICS).items()}
    for line in text.splitlines():
        if not line or line.startswith('#'):
            continue
        match = re.fullmatch(r'([a-zA-Z_][a-zA-Z0-9_]*)(?:\{[^\n]*\})?\s+(\S+)(?:\s+\d+)?', line)
        if match and re.fullmatch(r'minio_[a-z_]{1,100}', match[1]) and 'scanner' in match[1] and len(scanner_names) < 32:
            scanner_names.append(match[1])
        if not match or match[1] not in reverse:
            continue
        name = reverse[match[1]]
        try:
            value = Decimal(match[2])
        except InvalidOperation:
            raise ValueError('Scanner counter is not a valid number') from None
        if name in result or not value.is_finite() or not 0 <= value <= 2 ** 64 - 1 or value != value.to_integral_value():
            raise ValueError('Scanner metrics require one finite nonnegative integer series per counter')
        result[name] = int(value)
    if require_all and set(result) != set(SCANNER_METRICS):
        raise ScannerMetricError({'missingCounters': sorted(set(SCANNER_METRICS) - set(result)),
                                  'availableScannerSeries': scanner_names})
    if not require_all and not result and 'minio_scanner_last_activity_seconds' not in text:
        raise ScannerMetricError({'stage': 'scanner-collector-not-observable'})
    return result


def merge_explicit_zero_counters(realtime, explicit):
    result = dict(realtime)
    attested = []
    for name in SCANNER_METRICS:
        if name in result:
            continue
        if name not in explicit or explicit[name] != 0:
            raise ScannerMetricError({'stage': 'unobservable-counter', 'counter': name})
        result[name] = explicit[name]
        attested.append(name)
    return result, attested


def metric_response(path):
    if path not in ('/minio/metrics/v3/scanner', '/minio/v2/metrics/cluster'):
        raise ValueError('Only reviewed fixture metric endpoints are allowed')
    connection = http.client.HTTPConnection(endpoint(), timeout=5)
    try:
        connection.request('GET', path)
        response = connection.getresponse()
        body = response.read(1024 * 1024 + 1)
        if response.status != 200 or len(body) > 1024 * 1024:
            raise ScannerMetricError({'httpStatus': response.status, 'responseBytes': len(body)})
        return body.decode('utf-8')
    finally:
        connection.close()


def scanner_metrics(require_all=True):
    global SCANNER_READY
    if not SCANNER_READY:
        wait_fixture_ready()
        SCANNER_READY = True
    counters = parse_scanner_metrics(metric_response('/minio/metrics/v3/scanner'), require_all=False)
    if not require_all or set(counters) == set(SCANNER_METRICS):
        return counters
    v2_names = {key: value.replace('minio_scanner_', 'minio_node_scanner_') for key, value in SCANNER_METRICS.items()}
    explicit = parse_scanner_metrics(metric_response('/minio/v2/metrics/cluster'), names=v2_names)
    realtime = parse_scanner_metrics(metric_response('/minio/metrics/v3/scanner'), require_all=False)
    counters, attested = merge_explicit_zero_counters(realtime, explicit)
    return {**counters, 'explicitZeroCounters': attested}


def wait_fixture_ready():
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        connection = http.client.HTTPConnection(endpoint(), timeout=1)
        try:
            connection.request('GET', '/minio/health/ready')
            if connection.getresponse().status == 200:
                return
        except (OSError, http.client.HTTPException):
            pass
        finally:
            connection.close()
        time.sleep(.2)
    raise ScannerMetricError({'stage': 'readiness', 'budgetSeconds': 30})


def scanner_snapshot():
    counters = scanner_metrics()
    stat = Path('/proc/1/stat').read_text()
    if stat.split('(', 1)[1].split(')', 1)[0] != 'minio':
        raise ValueError('Scanner measurement must share the owned MinIO PID namespace')
    fields = stat.split(')', 1)[1].split()
    io_values = {line.split(':', 1)[0]: int(line.split(':', 1)[1])
                 for line in Path('/proc/1/io').read_text().splitlines()}
    status = Path('/proc/1/status').read_text()
    resident = re.search(r'^VmRSS:\s+(\d+) kB$', status, re.M)
    peak = re.search(r'^VmHWM:\s+(\d+) kB$', status, re.M)
    if not resident or not peak:
        raise ValueError('MinIO process memory is not observable')
    return {**counters, 'cpuSeconds': (int(fields[11]) + int(fields[12])) / os.sysconf('SC_CLK_TCK'),
            'startTicks': int(fields[19]), 'readBytes': io_values['read_bytes'], 'logicalReadBytes': io_values['rchar'],
            'residentBytes': int(resident[1]) * 1024, 'processPeakBytes': int(peak[1]) * 1024}


def scanner_delta(before, after):
    names = [*SCANNER_METRICS, 'cpuSeconds', 'readBytes', 'logicalReadBytes']
    if before['startTicks'] != after['startTicks'] or any(after[name] < before[name] for name in names):
        raise ValueError('Scanner process identity or cumulative counters changed')
    return {name: after[name] - before[name] for name in names}


def scan_cycles(cycles, seconds):
    if type(cycles) is not int or cycles not in (1, 2) or type(seconds) is not int or not 60 <= seconds <= 1800:
        raise ValueError('Scanner completion diagnosis must remain within two cycles and thirty minutes')
    started = time.monotonic()
    deadline = started + seconds
    baseline = None
    samples = []
    next_progress = started
    while time.monotonic() < deadline:
        try:
            snapshot = scanner_snapshot()
        except ScannerMetricError as error:
            if baseline is not None or 'missingCounters' not in error.diagnostics:
                raise
            samples.append({'elapsedSeconds': time.monotonic() - started, 'countersObservable': False,
                            'missingCounters': error.diagnostics['missingCounters']})
            time.sleep(min(5, max(0, deadline - time.monotonic())))
            continue
        snapshot['elapsedSeconds'] = time.monotonic() - started
        samples.append(snapshot)
        idle = snapshot['bucketsStarted'] == snapshot['bucketsFinished']
        if baseline is None:
            if idle and snapshot['bucketsFinished'] > 0:
                baseline = snapshot
        else:
            delta = scanner_delta(baseline, snapshot)
            if idle and delta['bucketsFinished'] >= cycles:
                return {'complete': delta['bucketsFinished'] == cycles, 'cyclesRequested': cycles,
                        'warmupSeconds': baseline['elapsedSeconds'], 'measuredSeconds': snapshot['elapsedSeconds'] - baseline['elapsedSeconds'],
                        'baseline': baseline, 'after': snapshot, 'work': delta, 'samples': samples,
                        'cpuScope': 'owned MinIO PID1, all threads; includes metric requests',
                        'limitations': ['Fresh cache and deep-scan history may differ from production',
                                        'Process read_bytes does not identify all mapped or filesystem-specific I/O']}
        if time.monotonic() >= next_progress:
            print(json.dumps({'scannerPhase': 'warmup' if baseline is None else 'measurement',
                              'elapsedSeconds': round(snapshot['elapsedSeconds'], 1),
                              'bucketsFinished': snapshot['bucketsFinished'], 'objectsScanned': snapshot['objects']}), flush=True)
            next_progress = time.monotonic() + 30
        time.sleep(min(5, max(0, deadline - time.monotonic())))
    return {'complete': False, 'cyclesRequested': cycles, 'budgetSeconds': seconds,
            'baseline': baseline, 'samples': samples, 'reason': 'completion-budget-exhausted'}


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
        elif sys.argv[1] == 'metrics':
            observed = scanner_metrics(require_all=False)
            result = {'observedCounters': observed, 'completeCounterSchema': set(observed) == set(SCANNER_METRICS),
                      'missingCounters': sorted(set(SCANNER_METRICS) - set(observed))}
        elif sys.argv[1] == 'scan':
            result = scan_cycles(int(os.environ['FIXTURE_SCANNER_CYCLES']), int(os.environ['FIXTURE_SCANNER_SECONDS']))
        else:
            raise ValueError('Unsupported fixture worker mode')
        Path('/work/' + sys.argv[1] + '-result.json').write_text(json.dumps(result, indent=2) + '\n')
        print(json.dumps(result), flush=True)
    except Exception as failure:
        details = {'failureType': type(failure).__name__, 'diagnostics': getattr(failure, 'diagnostics', None)}
        Path('/work/' + sys.argv[1] + '-failure.json').write_text(json.dumps(details, indent=2) + '\n')
        print(json.dumps(details), flush=True)
        raise SystemExit(1)
