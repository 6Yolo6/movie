"""Bounded source lifecycle diagnosis using the cached deployed code and loopback substitutes."""

from concurrent.futures import ThreadPoolExecutor
import hashlib
import http.client
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
import sys
import threading
import time


COUNTERS = ('home', 'powGet', 'powPost', 'loginGet', 'loginPost')
SOURCE = Path('/app/gying_crawler.py')
MAX_BODY = 65536


def counts_delta(before, after):
    if set(before) != set(COUNTERS) or set(after) != set(COUNTERS):
        raise ValueError('Only fixed upstream counters are allowed')
    if any(type(before[name]) is not int or type(after[name]) is not int
           or not 0 <= before[name] <= after[name] for name in COUNTERS):
        raise ValueError('Upstream counters must be monotonic nonnegative integers')
    return {name: after[name] - before[name] for name in COUNTERS}


def business_digest(payload, base_url):
    expected = {'items': [{'typeCode': 'mv', 'mid': 'LC01', 'title': 'Fixture lifecycle film',
                           'year': 2025, 'qualities': ['1080P'], 'detailUrl': base_url + '/mv/LC01'}]}
    if payload != expected:
        raise ValueError('The real recent endpoint must return the complete nonempty fixture result')
    return hashlib.sha256(json.dumps(payload, sort_keys=True).encode()).hexdigest()


class UpstreamState:
    def __init__(self):
        self.lock = threading.Lock()
        self.counters = {name: 0 for name in COUNTERS}
        self.hold_next_home = False
        self.pending = threading.Event()
        self.release = threading.Event()

    def count(self, name):
        with self.lock:
            self.counters[name] += 1

    def snapshot(self):
        with self.lock:
            return dict(self.counters)

    def hold(self):
        with self.lock:
            self.hold_next_home = True
            self.pending.clear()
            self.release.clear()


class UpstreamHandler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *arguments):
        pass

    def respond(self, status, payload, cookie=None):
        body = payload.encode() if isinstance(payload, str) else json.dumps(payload).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'text/html; charset=utf-8' if isinstance(payload, str) else 'application/json')
        self.send_header('Content-Length', str(len(body)))
        if cookie:
            self.send_header('Set-Cookie', cookie + '; Path=/; HttpOnly')
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        state = self.server.fixture_state
        if self.path == '/res/pow':
            state.count('powGet')
            self.respond(200, {'N': '101', 'x': '2', 't': 16})
            return
        if self.path == '/user/login':
            state.count('loginGet')
            self.respond(200, '<html>fixture login</html>')
            return
        if self.path != '/':
            self.respond(404, {'error': 'Unknown fixture route'})
            return
        state.count('home')
        cookies = SimpleCookie()
        cookies.load(self.headers.get('Cookie', ''))
        if 'fixture_pow' not in cookies:
            self.respond(419, {'code': 419})
            return
        if 'fixture_login' not in cookies:
            self.respond(200, '<html>未登录，访问受限</html>')
            return
        with state.lock:
            hold = state.hold_next_home
            state.hold_next_home = False
        if hold:
            state.pending.set()
            if not state.release.wait(8):
                self.respond(504, {'error': 'Fixture release deadline expired'})
                return
        groups = [{'ty': 'mv', 't': ['Fixture lifecycle film'], 'i': ['LC01'],
                   'a': [[2025]], 'q': [['1080P']]}]
        self.respond(200, '_obj.inlist=' + json.dumps(groups) + ';_obj.footer={};')

    def do_POST(self):
        length = int(self.headers.get('Content-Length', '0'))
        if not 0 <= length <= 4096 or len(self.rfile.read(length)) != length:
            self.respond(400, {'error': 'Bounded fixture body required'})
            return
        if self.path == '/res/pow':
            self.server.fixture_state.count('powPost')
            self.respond(200, {'success': True}, 'fixture_pow=accepted')
        elif self.path == '/user/login':
            self.server.fixture_state.count('loginPost')
            self.respond(200, {'code': 200}, 'fixture_login=accepted')
        else:
            self.respond(404, {'error': 'Publishing and database actions are not provided by this fixture'})


class FixtureUpstream(ThreadingHTTPServer):
    daemon_threads = True


def process_memory(identifier):
    fields = {}
    for line in Path(f'/proc/{identifier}/status').read_text().splitlines():
        name, _, value = line.partition(':')
        if name in ('VmRSS', 'VmHWM'):
            fields[name] = int(value.split()[0]) * 1024
    if set(fields) != {'VmRSS', 'VmHWM'}:
        raise ValueError('Required source process memory counters are missing')
    return fields


class SourceProcess:
    def __init__(self, base_url, api_token):
        with socket.socket() as reservation:
            reservation.bind(('127.0.0.1', 0))
            self.port = reservation.getsockname()[1]
        self.api_token = api_token
        environment = {**os.environ, 'GYING_BASE_URL': base_url, 'GYING_SOURCE_API_TOKEN': api_token,
                       'GYING_DB_HOST': '127.0.0.1', 'GYING_DB_PORT': '65535', 'GYING_DB_USER': 'fixture_user',
                       'GYING_DB_PASSWORD': 'fixture-unused-database', 'GYING_COOKIE': '',
                       'GYING_USERNAME': 'fixture-env-user', 'GYING_PASSWORD': 'fixture-unused-login',
                       'GYING_TARGET_USER': 'fixture-env-target', 'GYING_REQUEST_INTERVAL_MS': '1000',
                       'GYING_ACTIVITY_ENABLED': 'true', 'PYTHONDONTWRITEBYTECODE': '1', 'NO_PROXY': '*',
                       'GYING_MINIO_ENDPOINT': '127.0.0.1:65534', 'GYING_MINIO_ACCESS_KEY': '',
                       'GYING_MINIO_SECRET_KEY': ''}
        started = time.perf_counter_ns()
        self.process = subprocess.Popen([sys.executable, str(SOURCE), 'serve', '--host', '127.0.0.1',
                                         '--port', str(self.port)], cwd=SOURCE.parent, env=environment,
                                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            deadline = time.monotonic() + 12
            while time.monotonic() < deadline:
                if self.process.poll() is not None:
                    raise RuntimeError('The cached source process exited before readiness')
                try:
                    status, body, _ = self.request('GET', '/health', authenticated=False, timeout=1)
                    if status != 200 or body != {'ok': True}:
                        raise ValueError('Health contract differs')
                    self.ready_millis = (time.perf_counter_ns() - started) / 1e6
                    return
                except (ConnectionError, TimeoutError, http.client.HTTPException):
                    time.sleep(.05)
            raise TimeoutError('Source process readiness exceeded the frozen budget')
        except BaseException:
            self.close()
            raise

    def request(self, method, path, payload=None, authenticated=True, timeout=20):
        headers = {'Connection': 'close'}
        if authenticated:
            headers['X-Internal-Token'] = self.api_token
        body = None
        if payload is not None:
            body = json.dumps(payload).encode()
            headers['Content-Type'] = 'application/json'
        connection = http.client.HTTPConnection('127.0.0.1', self.port, timeout=timeout)
        started = time.perf_counter_ns()
        try:
            connection.request(method, path, body, headers)
            response = connection.getresponse()
            content = response.read(MAX_BODY + 1)
            elapsed = (time.perf_counter_ns() - started) / 1e6
            if len(content) > MAX_BODY:
                raise ValueError('Source response exceeds the fixture budget')
            return response.status, json.loads(content), elapsed
        finally:
            connection.close()

    def close(self):
        if self.process.poll() is None:
            self.process.send_signal(signal.SIGTERM)
            try:
                self.process.wait(timeout=12)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(timeout=5)
                raise TimeoutError('Owned source child did not drain before the fixture deadline')
        if self.process.returncode != 0:
            raise RuntimeError('The owned source child did not exit normally')


def require_business(source, base_url):
    status, payload, elapsed = source.request('GET', '/recent?limit=1')
    if status != 200:
        raise ValueError('The real business endpoint did not succeed')
    return {'millis': elapsed, 'digest': business_digest(payload, base_url)}


def main():
    expected_sha = os.environ['FIXTURE_SOURCE_SHA256']
    source_sha = hashlib.sha256(SOURCE.read_bytes()).hexdigest()
    if source_sha != expected_sha or sys.version_info[:2] != (3, 12):
        raise ValueError('Cached source code or Python runtime differs')
    state = UpstreamState()
    upstream = FixtureUpstream(('127.0.0.1', 0), UpstreamHandler)
    upstream.fixture_state = state
    thread = threading.Thread(target=upstream.serve_forever, daemon=True)
    thread.start()
    base_url = 'http://127.0.0.1:' + str(upstream.server_port)
    api_token = secrets.token_urlsafe(32)
    rows = []
    source = None
    runtime_applied = False
    runtime_survives = None
    drained = None
    try:
        for generation in range(1, 4):
            source = SourceProcess(base_url, api_token)
            status, _, _ = source.request('GET', '/account', authenticated=False)
            if status != 401:
                raise ValueError('Anonymous account access must still be rejected')
            status, account, _ = source.request('GET', '/account')
            if status != 200:
                raise ValueError('Authenticated account inspection failed')
            if generation == 2:
                runtime_survives = account.get('source') == 'RUNTIME' and account.get('username') == 'fixture-runtime-user'
            memory_ready = process_memory(source.process.pid)
            before = state.snapshot()
            if generation == 2:
                with ThreadPoolExecutor(max_workers=2) as executor:
                    pending = [executor.submit(require_business, source, base_url) for _ in range(2)]
                    cold = [future.result(timeout=20) for future in pending]
            else:
                cold = [require_business(source, base_url)]
            after_cold = state.snapshot()
            warm = require_business(source, base_url)
            after_warm = state.snapshot()
            rows.append({'generation': generation, 'concurrency': len(cold), 'readyMillis': source.ready_millis,
                         'cold': cold, 'warm': warm, 'coldUpstream': counts_delta(before, after_cold),
                         'warmUpstream': counts_delta(after_cold, after_warm), 'memoryReady': memory_ready,
                         'memoryAfterBusiness': process_memory(source.process.pid)})
            if generation == 1:
                status, account, _ = source.request('POST', '/account', {
                    'username': 'fixture-runtime-user', 'targetUser': 'fixture-runtime-target', 'clearCookie': True})
                runtime_applied = status == 200 and account.get('source') == 'RUNTIME' and account.get('username') == 'fixture-runtime-user'
                if not runtime_applied:
                    raise ValueError('The runtime account configuration was not applied')
            if generation == 2:
                state.hold()
                with ThreadPoolExecutor(max_workers=1) as executor:
                    pending = executor.submit(require_business, source, base_url)
                    if not state.pending.wait(5):
                        raise TimeoutError('The actual business handler did not reach the controlled upstream')
                    source.process.send_signal(signal.SIGTERM)
                    time.sleep(.7)
                    alive = source.process.poll() is None
                    released_at = time.perf_counter_ns()
                    state.release.set()
                    response = pending.result(timeout=12)
                    source.close()
                    drained = {'aliveWhileBusinessBlocked': alive, 'businessDigest': response['digest'],
                               'exitCode': source.process.returncode,
                               'releaseToExitMillis': (time.perf_counter_ns() - released_at) / 1e6}
                    if not alive:
                        raise ValueError('The cached source exited before the active business completed')
            source.close()
            source = None
        result = {'schema': 1, 'protocolComplete': True, 'sourceSha256': source_sha, 'pythonVersion': sys.version.split()[0],
                  'rows': rows, 'runtimeAccountApplied': runtime_applied, 'runtimeAccountSurvivesRestart': runtime_survives,
                  'drain': drained, 'productionReady': False,
                  'limitations': ['Loopback fixture uses real cached source HTTP/auth/PoW parsing, not real GYING/TLS',
                                  'Three process generations are diagnostics, not P95 or a seven-day duty cycle',
                                  'Database writes, publication/UNKNOWN and host wake-up ownership remain unverified',
                                  'Source child RSS/high-water marks exclude observer/upstream; fixture has one shared CPU/256MiB']}
        encoded = json.dumps(result).encode()
        if len(encoded) > 131072:
            raise ValueError('Lifecycle receipt exceeds the frozen byte budget')
        print(encoded.decode(), flush=True)
    finally:
        state.release.set()
        try:
            if source is not None:
                source.close()
        finally:
            upstream.shutdown()
            upstream.server_close()
            thread.join(timeout=5)


if __name__ == '__main__':
    try:
        main()
    except BaseException as failure:
        print(json.dumps({'protocolComplete': False, 'failureType': type(failure).__name__}), flush=True)
        raise SystemExit(1)
