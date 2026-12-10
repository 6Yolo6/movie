import concurrent.futures
import hashlib
import http.client
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import time


COUNT = int(os.getenv('ACTIVITY_PROFILE_COUNT', '2000'))
PORT = 18091
TOKEN = 'fixture-only-performance-token-xxxxxxxx'
SERVICE = '''import sys
sys.path.insert(0, '/app')
import gying_crawler as source
source.fetch_recent_movies = lambda limit: [{'id':'fixture-'+str(index),'title':'fixture movie'} for index in range(min(limit,30))]
server=source.BoundedThreadingHTTPServer(('127.0.0.1',18091),source.GyingSourceApiHandler)
source.serve_source(server)
'''


def cpu_seconds(pid):
    fields = Path('/proc/' + str(pid) + '/stat').read_text().rsplit(')', 1)[1].split()
    return (int(fields[11]) + int(fields[12])) / os.sysconf('SC_CLK_TCK')


def memory(pid):
    fields = dict(line.split(':', 1) for line in Path('/proc/' + str(pid) + '/status').read_text().splitlines() if ':' in line)
    return {name: int(fields[name].strip().split()[0]) * 1024 for name in ('VmRSS', 'VmHWM')}


def request(path, authorized):
    started = time.perf_counter_ns()
    connection = http.client.HTTPConnection('127.0.0.1', PORT, timeout=5)
    try:
        headers = {'Connection': 'close'}
        if authorized:
            headers['X-Internal-Token'] = TOKEN
        connection.request('GET', path, headers=headers)
        response = connection.getresponse()
        body = response.read(64 * 1024)
        if response.read(1):
            raise ValueError('Bounded fixture response exceeded the budget')
        reply = {'status': response.status, 'version': response.version,
                 'contentType': response.getheader('Content-Type'), 'body': body.decode('utf-8')}
        return (time.perf_counter_ns() - started) / 1e6, hashlib.sha256(json.dumps(reply, sort_keys=True).encode()).hexdigest(), reply
    finally:
        connection.close()


def main():
    environment = dict(os.environ, GYING_SOURCE_API_TOKEN=TOKEN, GYING_DB_HOST='127.0.0.1',
                       GYING_DB_USER='fixture-user', GYING_DB_PASSWORD='fixture-only-unused', GYING_DB_NAME='fixture')
    rows = []
    with Path('/tmp/source-service.log').open('wb') as log:
        process = subprocess.Popen([sys.executable, '-c', SERVICE], env=environment, stdout=log, stderr=log)
        try:
            deadline = time.monotonic() + 20
            while True:
                try:
                    if request('/health', False)[2]['status'] != 200:
                        raise RuntimeError('Fixture readiness differs')
                    break
                except OSError:
                    if process.poll() is not None or time.monotonic() >= deadline:
                        raise
                    time.sleep(0.05)
            cases = ([('health', '/health', False, 200)] if os.getenv('ACTIVITY_PROFILE_CASES') == 'health' else
                     [('health', '/health', False, 200), ('denied', '/account', False, 401),
                      ('read', '/recent?limit=30', True, 200), ('invalid', '/recent?limit=invalid', True, 400)])
            with concurrent.futures.ThreadPoolExecutor(max_workers=4) as executor:
                for name, path, authorized, expected in cases:
                    for unused in range(200):
                        request(path, authorized)
                    before_cpu = cpu_seconds(process.pid)
                    started = time.perf_counter_ns()
                    samples = list(executor.map(lambda unused: request(path, authorized), range(COUNT)))
                    duration = (time.perf_counter_ns() - started) / 1e6
                    used_cpu = cpu_seconds(process.pid) - before_cpu
                    digests = sorted(set(sample[1] for sample in samples))
                    if len(digests) != 1 or any(sample[2]['status'] != expected for sample in samples):
                        raise RuntimeError('Fixture responses differ within the work unit')
                    latency = [sample[0] for sample in samples]
                    rows.append({'case': name, 'count': COUNT, 'cpuSeconds': used_cpu, 'elapsedMillis': duration,
                                 'p95Millis': sorted(latency)[int(COUNT * .95) - 1], 'latencyMillis': latency,
                                 'digest': digests[0], 'memory': memory(process.pid)})
        finally:
            if process.poll() is None:
                process.send_signal(signal.SIGTERM)
            try:
                exit_code = process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
                raise RuntimeError('Fixture process did not finish its graceful stop')
    lines = Path('/tmp/source-service.log').read_text().splitlines()
    summaries = [json.loads(line) for line in lines if line.startswith('{"event":"service_activity"')]
    enabled = os.getenv('GYING_ACTIVITY_ENABLED') == 'true'
    if exit_code or (enabled and (not summaries or summaries[-1]['phase'] != 'stop' or summaries[-1]['active'] or summaries[-1]['connections'])):
        raise RuntimeError('Source activity shutdown summary is incomplete')
    print(json.dumps({'role': 'source', 'enabled': enabled, 'countPerCase': COUNT, 'rows': rows,
                      'exit': exit_code, 'summaries': summaries, 'logBytes': Path('/tmp/source-service.log').stat().st_size}))


if __name__ == '__main__':
    main()
