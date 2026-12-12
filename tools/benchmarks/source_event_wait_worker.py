"""Measure unchanged resident source request handling and idle waiting on loopback-only fixtures."""
import contextlib
import hashlib
import http.client
import io
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import time


SOURCE_SCRIPT = '''import hashlib,json,os,sys
from pathlib import Path
sys.path.insert(0,'/source/crawler')
import gying_crawler as source
if hashlib.sha256(Path('/source/crawler/gying_crawler.py').read_bytes()).hexdigest()!=os.environ['FIXTURE_SOURCE_SHA256']:
    raise ValueError('Source bytes differ')
source.fetch_recent_movies=lambda limit:[{'id':'fixture','title':'public fixture'}]
server=source.BoundedThreadingHTTPServer(('127.0.0.1',0),source.GyingSourceApiHandler)
Path('/tmp/source-port').write_text(str(server.server_port))
source.serve_source(server)
'''
TOKEN = 'isolated-event-wait-fixture-token'


def process_counters(pid):
    root = Path('/proc') / str(pid)
    raw = (root / 'task' / str(pid) / 'schedstat').read_text().split()
    status = {}
    for line in (root / 'status').read_text().splitlines():
        key, separator, value = line.partition(':')
        if key in ('VmRSS', 'VmHWM', 'voluntary_ctxt_switches', 'nonvoluntary_ctxt_switches'):
            status[key] = int(value.strip().split()[0]) * (1024 if key.startswith('Vm') else 1)
    if len(status) != 4:
        raise ValueError('Source process counter scope differs')
    status['mainCpuNs'] = int(raw[0])
    status['cpuTicks'] = os.sysconf('SC_CLK_TCK')
    return status


def fixture_counters():
    root = Path('/sys/fs/cgroup')
    values = dict(line.split() for line in (root / 'cpu.stat').read_text().splitlines())
    return dict(cpuUsec=int(values['usage_usec']), memoryCurrent=int((root / 'memory.current').read_text()),
                memoryPeak=int((root / 'memory.peak').read_text()))


def request(port, path, authenticated):
    connection = http.client.HTTPConnection('127.0.0.1', port, timeout=5)
    try:
        headers = {'Connection': 'close'}
        if authenticated:
            headers['X-Internal-Token'] = TOKEN
        started = time.perf_counter_ns()
        connection.request('GET', path, headers=headers)
        response = connection.getresponse()
        body = response.read(65537)
        if len(body) > 65536:
            raise ValueError('Response exceeds fixture budget')
        return dict(status=response.status, body=body.decode(), elapsedNs=time.perf_counter_ns() - started)
    finally:
        connection.close()


def main():
    mode = os.environ['FIXTURE_EVENT_MODE']
    if mode not in ('idle', 'requests'):
        raise ValueError('Use a fixed event-wait profile mode')
    environment = dict(os.environ, GYING_SOURCE_API_TOKEN=TOKEN, GYING_ACTIVITY_ENABLED='true',
        GYING_DB_HOST='127.0.0.1', GYING_USERNAME='', GYING_PASSWORD='', GYING_COOKIE='')
    output = Path('/results/child.stdout.log')
    error = Path('/results/child.stderr.log')
    with output.open('wb') as stdout, error.open('wb') as stderr:
        child = subprocess.Popen([sys.executable, '-c', SOURCE_SCRIPT], env=environment, stdout=stdout, stderr=stderr)
        try:
            deadline = time.monotonic() + 10
            while not Path('/tmp/source-port').exists():
                if child.poll() is not None or time.monotonic() > deadline:
                    raise ValueError('Resident source did not become ready')
                time.sleep(.01)
            port = int(Path('/tmp/source-port').read_text())
            ready = request(port, '/health', False)
            if ready['status'] != 200 or json.loads(ready['body']) != {'ok': True}:
                raise ValueError('Resident source health contract differs')
            time.sleep(.1)
            before = process_counters(child.pid)
            whole_before = fixture_counters()
            started = time.monotonic_ns()
            result = dict(mode=mode, sourceSha256=os.environ['FIXTURE_SOURCE_SHA256'],
                before=before, fixtureBefore=whole_before, productionReady=False)
            if mode == 'idle':
                time.sleep(125)
                result['requests'] = 0
            else:
                cases = [('health', '/health', False), ('protected', '/account', False),
                    ('recent', '/recent?limit=1', True), ('missing', '/fixture-missing', True)]
                rows = []
                for name, path, authenticated in cases:
                    samples = []
                    digest = hashlib.sha256()
                    cpu_start = process_counters(child.pid)['mainCpuNs']
                    case_cpu = fixture_counters()['cpuUsec']
                    for iteration in range(2000):
                        response = request(port, path, authenticated)
                        samples.append(response.pop('elapsedNs'))
                        digest.update(json.dumps(response, sort_keys=True, separators=(',', ':')).encode())
                    samples.sort()
                    rows.append(dict(case=name, count=2000, digest=digest.hexdigest(),
                        p95Ns=samples[1899], mainCpuNs=process_counters(child.pid)['mainCpuNs'] - cpu_start,
                        wholeFixtureCpuUsec=fixture_counters()['cpuUsec'] - case_cpu))
                result['rows'] = rows
                result['requests'] = 8000
            result.update(after=process_counters(child.pid), fixtureAfter=fixture_counters(),
                          measuredElapsedNs=time.monotonic_ns() - started)
            signalled = time.monotonic_ns()
            child.send_signal(signal.SIGTERM)
            child.wait(timeout=5)
            result.update(signalToExitNs=time.monotonic_ns() - signalled, exit=child.returncode,
                mainIdleCpuNs=result['after']['mainCpuNs'] - before['mainCpuNs'],
                wholeFixtureCpuUsec=result['fixtureAfter']['cpuUsec'] - whole_before['cpuUsec'],
                voluntarySwitches=result['after']['voluntary_ctxt_switches'] - before['voluntary_ctxt_switches'])
            if child.returncode or error.stat().st_size:
                raise ValueError('Resident source failed shutdown or wrote stderr')
        finally:
            if child.poll() is None:
                child.send_signal(signal.SIGTERM)
                try:
                    child.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait(timeout=5)
                    raise ValueError('Owned source child failed bounded shutdown')
    from service_activity_report import extract, summarize
    activity = summarize(extract(output.read_bytes()))
    window = activity['windows'][0]
    if (len(activity['windows']) != 1 or not window['includesStart'] or not window['includesStop']
            or window['activeAtEnd'] or window['connectionsAtEnd'] or window['emitFailures']
            or window['requestStarts'] != result['requests'] + 1):
        raise ValueError('Complete source activity or successful request accounting differs')
    if mode == 'idle' and (window['snapshots'] < 4 or window['maxSummaryGapSeconds'] > 65):
        raise ValueError('Idle waiting lost the existing minute-summary contract')
    result['activity'] = activity
    result['limitations'] = ['Main-thread schedstat excludes request threads; whole fixture CPU includes all children and observer',
        'Voluntary context switches locate waiting work; they are not an exact syscall counter',
        'No real upstream, SQL, login, external side effects or service-stop policy']
    Path('/results/profile.json').write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(dict(mode=mode, requests=result['requests'], mainCpuNs=result['mainIdleCpuNs'],
                         wholeFixtureCpuUsec=result['wholeFixtureCpuUsec'], productionReady=False)))


if __name__ == '__main__':
    main()
