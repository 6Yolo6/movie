"""Read-only, bounded production cgroup sampling; no API requests or service/configuration changes."""
import argparse
import collections
import datetime as dt
import hashlib
import json
from pathlib import Path
import shutil
import statistics
import subprocess
import time


CONTAINERS = ('gying-movie-backend-1', 'minio-server', 'openclaw-openclaw-gateway-1',
              'gying-movie-frontend-1', 'gying-movie-gying-source-1', 'gying-movie-social-publisher-1')
READ_COUNTERS = 'for metric in cpu.stat memory.current memory.peak memory.events memory.stat io.stat; do printf "\\n[%s]\\n" "$metric"; cat "/sys/fs/cgroup/$metric" || exit 1; done; printf "\\n[process.io]\\n"; cat /proc/1/io || exit 1; printf "\\n[process.tasks]\\n"; for task in /proc/1/task/*; do tid=${task##*/}; comm=$(cat "$task/comm" 2>/dev/null) || continue; line=$(cat "$task/stat" 2>/dev/null) || continue; rest=${line##*) }; set -- $rest; printf "%s %s %s %s\\n" "$tid" "$comm" "${12}" "${13}"; done; printf "\\n[network]\\n"; cat /proc/net/dev'


def command(arguments):
    observed = subprocess.run(arguments, capture_output=True, timeout=30)
    if observed.returncode:
        raise RuntimeError('Read-only runtime collection command failed')
    return observed.stdout.decode('utf-8').strip()


def identities(names):
    result = {}
    for facts in json.loads(command(['docker', 'inspect', *names])):
        name = facts['Name'].lstrip('/')
        if not facts['State']['Running']:
            raise RuntimeError('Selected runtime is not running')
        result[name] = {'id': facts['Id'], 'image': facts['Image'], 'startedAt': facts['State']['StartedAt'],
                        'memoryLimitBytes': facts['HostConfig']['Memory'], 'nanoCpus': facts['HostConfig']['NanoCpus']}
    if set(result) != set(names):
        raise RuntimeError('Selected runtime identity set differs')
    return result


def parse_counters(text):
    sections = {}
    section = None
    for line in text.splitlines():
        if line.startswith('[') and line.endswith(']'):
            section = line[1:-1]
            if section in sections:
                raise ValueError('Duplicate runtime counter section')
            sections[section] = []
        elif line.strip():
            if section is None:
                raise ValueError('Counters need explicit section headers')
            sections[section].append(line.strip())
    if set(sections) != {'cpu.stat', 'memory.current', 'memory.peak', 'memory.events', 'memory.stat', 'io.stat', 'process.io', 'process.tasks', 'network'}:
        raise ValueError('Required runtime counter is absent')
    counters = {name: dict((key, int(value)) for key, value in (line.split() for line in sections[name]))
                for name in ('cpu.stat', 'memory.events', 'memory.stat')}
    if 'usage_usec' not in counters['cpu.stat'] or not {'anon', 'file'} <= set(counters['memory.stat']):
        raise ValueError('Required CPU or memory field is absent')
    receive = transmit = loopback_receive = loopback_transmit = 0
    for line in sections['network']:
        interface, separator, data = line.partition(':')
        if not separator:
            continue
        values = data.split()
        if len(values) != 16:
            raise ValueError('Unexpected network counter format')
        if interface.strip() == 'lo':
            loopback_receive += int(values[0])
            loopback_transmit += int(values[8])
        else:
            receive += int(values[0])
            transmit += int(values[8])
    io_totals = {'rbytes': 0, 'wbytes': 0, 'rios': 0, 'wios': 0}
    for line in sections['io.stat']:
        parts = line.split()
        if not parts or ':' not in parts[0]:
            raise ValueError('Unexpected cgroup I/O counter format')
        for item in parts[1:]:
            key, separator, value = item.partition('=')
            if not separator or not value.isdecimal():
                raise ValueError('Unexpected cgroup I/O counter value')
            if key in io_totals:
                io_totals[key] += int(value)
    process_io = {}
    for line in sections['process.io']:
        key, separator, value = line.partition(':')
        numeric = value.strip()
        if not separator or not numeric.lstrip('-').isdecimal() or numeric.startswith('-') and key.strip() != 'cancelled_write_bytes':
            raise ValueError('Unexpected process I/O counter format')
        process_io[key.strip()] = int(numeric)
    process_tasks = {}
    for line in sections['process.tasks']:
        tid, separator, remaining = line.partition(' ')
        parts = remaining.rsplit(' ', 2)
        if not separator or not tid.isdecimal() or len(parts) != 3 or not parts[1].isdecimal() or not parts[2].isdecimal():
            raise ValueError('Unexpected per-thread CPU counter format')
        process_tasks[tid] = {'name': parts[0], 'userJiffies': int(parts[1]), 'systemJiffies': int(parts[2])}
    if not {'read_bytes', 'write_bytes', 'syscr', 'syscw', 'rchar', 'wchar'} <= set(process_io) or '1' not in process_tasks:
        raise ValueError('Required process I/O or PID1 thread counter is absent')
    return {'cpuUsec': counters['cpu.stat']['usage_usec'],
            'throttledUsec': counters['cpu.stat'].get('throttled_usec', 0),
            'memoryBytes': int(sections['memory.current'][0]), 'peakMemoryBytes': int(sections['memory.peak'][0]),
            'anonBytes': counters['memory.stat'].get('anon', 0), 'fileBytes': counters['memory.stat'].get('file', 0),
            'memoryEvents': counters['memory.events'], 'receiveBytes': receive, 'transmitBytes': transmit,
            'loopbackReceiveBytes': loopback_receive, 'loopbackTransmitBytes': loopback_transmit,
            'ioBytes': io_totals['rbytes'] + io_totals['wbytes'], 'ioReadBytes': io_totals['rbytes'],
            'ioWriteBytes': io_totals['wbytes'], 'ioReadOperations': io_totals['rios'], 'ioWriteOperations': io_totals['wios'],
            'processIo': process_io, 'processTasks': process_tasks}


def window(before, after):
    seconds = after['monotonic'] - before['monotonic']
    if seconds <= 0 or any(after[key] < before[key] for key in ('cpuUsec', 'receiveBytes', 'transmitBytes', 'throttledUsec',
                                                                 'loopbackReceiveBytes', 'loopbackTransmitBytes', 'ioReadBytes',
                                                                 'ioWriteBytes', 'ioReadOperations', 'ioWriteOperations')):
        raise ValueError('Runtime counters or sample clock reset')
    if any(after['processIo'][key] < before['processIo'][key] for key in ('read_bytes', 'write_bytes', 'syscr', 'syscw', 'rchar', 'wchar')):
        raise ValueError('Process I/O counters reset')
    cpu_seconds = (after['cpuUsec'] - before['cpuUsec']) / 1_000_000
    traffic = after['receiveBytes'] - before['receiveBytes'] + after['transmitBytes'] - before['transmitBytes']
    io_bytes = after['ioBytes'] - before['ioBytes']
    loopback = after['loopbackReceiveBytes'] - before['loopbackReceiveBytes'] + after['loopbackTransmitBytes'] - before['loopbackTransmitBytes']
    return {'seconds': seconds, 'cpuSeconds': cpu_seconds, 'cpuPercentOneCore': cpu_seconds / seconds * 100,
            'networkBytes': traffic, 'zeroNetworkDelta': traffic == 0,
            'loopbackBytes': loopback,
            'ioBytes': io_bytes, 'ioOperations': (after['ioReadOperations'] - before['ioReadOperations']) + (after['ioWriteOperations'] - before['ioWriteOperations']),
            'throttledSeconds': (after['throttledUsec'] - before['throttledUsec']) / 1_000_000}


def thread_cpu_deltas(samples):
    totals = collections.Counter()
    for previous, current in zip(samples, samples[1:]):
        for tid in set(previous['processTasks']) & set(current['processTasks']):
            before = previous['processTasks'][tid]
            after = current['processTasks'][tid]
            if after['name'] == before['name'] and after['userJiffies'] >= before['userJiffies'] and after['systemJiffies'] >= before['systemJiffies']:
                totals[before['name']] += after['userJiffies'] - before['userJiffies'] + after['systemJiffies'] - before['systemJiffies']
    return [{'name': name, 'cpuJiffies': ticks} for name, ticks in totals.most_common(8)]


def summarize(rows, names):
    summary = {}
    for name in names:
        samples = [row['containers'][name] for row in rows]
        windows = [window(before, after) for before, after in zip(samples, samples[1:])]
        quiet = [entry for entry in windows if entry['zeroNetworkDelta']]
        summary[name] = {'samples': len(samples), 'windows': len(windows),
                         'cpuSeconds': sum(entry['cpuSeconds'] for entry in windows),
                         'meanCpuPercentOneCore': None if not windows else sum(entry['cpuSeconds'] for entry in windows) / sum(entry['seconds'] for entry in windows) * 100,
                         'zeroNetworkWindows': len(quiet),
                         'zeroNetworkCpuSeconds': sum(entry['cpuSeconds'] for entry in quiet),
                         'loopbackBytes': sum(entry['loopbackBytes'] for entry in windows),
                         'zeroNetworkIoBytes': sum(entry['ioBytes'] for entry in quiet),
                         'ioBytes': samples[-1]['ioBytes'] - samples[0]['ioBytes'],
                         'ioReadBytes': samples[-1]['ioReadBytes'] - samples[0]['ioReadBytes'],
                         'ioWriteBytes': samples[-1]['ioWriteBytes'] - samples[0]['ioWriteBytes'],
                         'ioReadOperations': samples[-1]['ioReadOperations'] - samples[0]['ioReadOperations'],
                         'ioWriteOperations': samples[-1]['ioWriteOperations'] - samples[0]['ioWriteOperations'],
                         'processReadBytes': samples[-1]['processIo'].get('read_bytes', 0) - samples[0]['processIo'].get('read_bytes', 0),
                         'processWriteBytes': samples[-1]['processIo'].get('write_bytes', 0) - samples[0]['processIo'].get('write_bytes', 0),
                         'topCpuThreads': thread_cpu_deltas(samples),
                         'medianMemoryBytes': statistics.median(entry['memoryBytes'] for entry in samples),
                         'firstMemoryBytes': samples[0]['memoryBytes'], 'lastMemoryBytes': samples[-1]['memoryBytes'],
                         'lastAnonBytes': samples[-1]['anonBytes'], 'lastFileBytes': samples[-1]['fileBytes'],
                         'lifetimePeakMemoryBytes': samples[-1]['peakMemoryBytes'],
                         'memoryEventDeltas': {key: samples[-1]['memoryEvents'].get(key, 0) - samples[0]['memoryEvents'].get(key, 0)
                                               for key in ('oom', 'oom_kill', 'max', 'high')}}
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--duration', type=int, default=1800)
    parser.add_argument('--interval', type=int, default=30)
    parser.add_argument('--containers', nargs='+', choices=CONTAINERS, default=list(CONTAINERS))
    arguments = parser.parse_args()
    if not 60 <= arguments.duration <= 1800 or not 15 <= arguments.interval <= 60:
        parser.error('Keep duration at 60–1800 seconds and interval at 15–60 seconds')
    names = list(dict.fromkeys(arguments.containers))
    repo = Path(command(['git', 'rev-parse', '--show-toplevel'])).resolve()
    output = arguments.output.resolve()
    if output.exists() or output == repo or output.is_relative_to(repo):
        raise ValueError('Use a new runtime evidence directory outside the workspace')
    ancestor = output.parent
    while not ancestor.exists():
        ancestor = ancestor.parent
    if shutil.disk_usage(ancestor).free < 16 * 1024 * 1024:
        raise RuntimeError('Existing evidence filesystem lacks bounded output space')
    before = identities(names)
    output.mkdir(parents=True)
    source_bytes = Path(__file__).read_bytes()
    (output / 'sampler-source.py').write_bytes(source_bytes)
    report = {'schemaVersion': 4, 'samplerSha256': hashlib.sha256(source_bytes).hexdigest(),
              'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'productionChanged': False,
              'durationSeconds': arguments.duration, 'intervalSeconds': arguments.interval,
              'runtimeBefore': before, 'complete': False, 'limitations': [
                  'Fixed existing quotas; no load generation, configuration changes, service restart or external publishing',
                  'Source CPU includes the tiny read-only counter probe and ordinary health/background work',
                  'Zero non-loopback network delta does not prove zero internal work; loopback is measured separately',
                  'Cgroup memory includes file cache; lifetime peak is not this sampling-window peak',
                  'This window is not a full natural task cycle, retained-after-GC proof, production P95 or capacity test']}
    rows = []
    started = time.monotonic()
    report['samples'] = 0
    (output / 'result.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    try:
        while True:
            if identities(names) != before:
                raise RuntimeError('Runtime identity or quota changed during observation')
            row = {'observedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'containers': {}}
            for name in names:
                value = parse_counters(command(['docker', 'exec', before[name]['id'], '/bin/sh', '-c', READ_COUNTERS]))
                value['monotonic'] = time.monotonic()
                row['containers'][name] = value
                if rows:
                    window(rows[-1]['containers'][name], value)
            rows.append(row)
            with (output / 'samples.jsonl').open('a', encoding='utf-8') as stream:
                stream.write(json.dumps(row) + '\n')
            elapsed = time.monotonic() - started
            report.update({'samples': len(rows), 'elapsedSeconds': elapsed, 'lastObservedAt': row['observedAt']})
            temporary = output / 'result.tmp.json'
            temporary.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
            temporary.replace(output / 'result.json')
            print(json.dumps({'samples': len(rows), 'elapsedSeconds': round(elapsed, 1), 'productionChanged': False}), flush=True)
            if elapsed >= arguments.duration:
                break
            time.sleep(max(0, min(arguments.interval * len(rows), arguments.duration) - elapsed))
        report['runtimeAfter'] = identities(names)
        report['complete'] = report['runtimeAfter'] == before
    except BaseException as failure:
        report['failureType'] = type(failure).__name__
        raise
    finally:
        report['finishedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        report['elapsedSeconds'] = time.monotonic() - started
        try:
            report['summary'] = summarize(rows, names) if rows else {}
        except Exception as failure:
            report['summaryFailureType'] = type(failure).__name__
            report['complete'] = False
        (output / 'result.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
        print(json.dumps({'output': str(output / 'result.json'), 'complete': report['complete']}), flush=True)
    if not report['complete']:
        raise RuntimeError('Runtime observation did not satisfy the complete-window gate')


if __name__ == '__main__':
    main()
