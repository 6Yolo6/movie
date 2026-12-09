"""Read backend HotSpot shared counters without attaching, requesting GC or exposing VM properties."""
import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
import re
import struct
import subprocess
import time


BACKEND = 'gying-movie-backend-1'
PERF_PATH = '/tmp/hsperfdata_gying/1'
COUNTER = re.compile(r'(?:sun\.os\.hrt\.(?:frequency|ticks)|sun\.gc\.(?:cause|lastCause|collector\.\d+\.(?:name|invocations|time|lastEntryTime|lastExitTime)|(?:metaspace|compressedclassspace)\.(?:used|capacity|maxCapacity)|generation\.\d+\.space\.\d+\.(?:name|used|capacity))|sun\.ci\.(?:totalCompiles|standardCompiles|osrCompiles|totalBailouts|totalInvalidates)|java\.ci\.totalTime|java\.threads\.(?:live|daemon))')
FLAG = re.compile(r'-(?:X(?:ms|mx|ss)\d+[kKmMgG]?|XX:(?:[+-](?:UseG1GC|G1PeriodicGCInvokesConcurrent|UseStringDeduplication|ExitOnOutOfMemoryError)|(?:MaxMetaspaceSize|ReservedCodeCacheSize)=\d+[kKmMgG]?|(?:G1PeriodicGCInterval|ActiveProcessorCount|MaxGCPauseMillis|MinHeapFreeRatio|MaxHeapFreeRatio)=\d+|G1PeriodicGCSystemLoadThreshold=\d+(?:\.\d+)?))')


def parse_perf(data):
    if not 32 <= len(data) <= 1024 * 1024 or data[:4] != bytes.fromhex('cafec0c0') or data[4] not in (0, 1) or data[5:8] != b'\x02\x00\x01':
        raise ValueError('Unsupported or inaccessible bounded HotSpot shared counter file')
    order = '<' if data[4] else '>'
    used, overflow, modified, offset, count = struct.unpack_from(order + 'iiqii', data, 8)
    if overflow or not 32 <= offset <= used <= len(data) or not 1 <= count <= 4096:
        raise ValueError('HotSpot shared counter header is inconsistent')
    selected = {}
    for _ in range(count):
        if offset + 20 > used:
            raise ValueError('HotSpot entry header is truncated')
        size, name_offset, vector_size = struct.unpack_from(order + 'iii', data, offset)
        kind = chr(data[offset + 12])
        data_offset = struct.unpack_from(order + 'i', data, offset + 16)[0]
        if size < 20 or offset + size > used or not 20 <= name_offset < size or not 20 <= data_offset < size or vector_size < 0:
            raise ValueError('HotSpot entry extent is invalid')
        entry = data[offset:offset + size]
        end = entry.find(b'\0', name_offset)
        if end == -1:
            raise ValueError('HotSpot counter name is not terminated')
        name = entry[name_offset:end].decode('utf-8')
        if COUNTER.fullmatch(name) or name == 'java.rt.vmArgs':
            if name in selected:
                raise ValueError('Duplicate HotSpot counter name')
            if kind == 'J' and vector_size == 0 and data_offset + 8 <= size:
                value = struct.unpack_from(order + 'q', entry, data_offset)[0]
            elif kind == 'B' and 0 < vector_size <= size - data_offset:
                value = entry[data_offset:data_offset + vector_size].split(b'\0', 1)[0].decode('utf-8')
            else:
                raise ValueError('Unsupported selected HotSpot counter representation')
            selected[name] = [flag for flag in value.split() if FLAG.fullmatch(flag)] if name == 'java.rt.vmArgs' else value
        offset += size
    if 'sun.os.hrt.frequency' not in selected or selected['sun.os.hrt.frequency'] <= 0:
        raise ValueError('HotSpot counter clock frequency is absent')
    return selected


def memory_summary(counters):
    names = [key.removesuffix('.used') for key in counters if re.fullmatch(r'sun\.gc\.generation\.\d+\.space\.\d+\.used', key)]
    if not names:
        raise ValueError('Heap space counters are absent')
    frequency = counters['sun.os.hrt.frequency']
    collectors = []
    for key in counters:
        if re.fullmatch(r'sun\.gc\.collector\.\d+\.name', key):
            prefix = key.removesuffix('.name')
            collectors.append({'name': counters[key], 'count': counters[prefix + '.invocations'],
                               'pauseSeconds': counters[prefix + '.time'] / frequency})
    compilation = {key.removeprefix('sun.ci.'): value for key, value in counters.items() if key.startswith('sun.ci.')}
    if 'java.ci.totalTime' in counters:
        compilation['elapsedSeconds'] = counters['java.ci.totalTime'] / frequency
    return {'heapUsedBytes': sum(counters[prefix + '.used'] for prefix in names),
            'heapCommittedBytes': sum(counters[prefix + '.capacity'] for prefix in names),
            'metaspaceUsedBytes': counters['sun.gc.metaspace.used'],
            'metaspaceCommittedBytes': counters['sun.gc.metaspace.capacity'],
            'compressedClassSpaceUsedBytes': counters['sun.gc.compressedclassspace.used'],
            'lastGcCause': counters['sun.gc.lastCause'], 'collectors': collectors, 'compilation': compilation,
            'uptimeSeconds': counters['sun.os.hrt.ticks'] / frequency,
            'memoryFlags': counters.get('java.rt.vmArgs', [])}


def identity():
    observed = subprocess.run(['docker', 'inspect', BACKEND], capture_output=True, timeout=20, check=True)
    facts = json.loads(observed.stdout)[0]
    if not facts['State']['Running'] or facts['Config']['User'] != 'gying':
        raise RuntimeError('Expected backend identity is not running')
    return {'id': facts['Id'], 'image': facts['Image'], 'startedAt': facts['State']['StartedAt'],
            'memoryLimit': facts['HostConfig']['Memory'], 'nanoCpus': facts['HostConfig']['NanoCpus']}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--duration', type=int, default=120)
    parser.add_argument('--interval', type=int, default=15)
    arguments = parser.parse_args()
    if not 30 <= arguments.duration <= 300 or not 10 <= arguments.interval <= 30:
        parser.error('Use a bounded 30–300 second observation with 10–30 second intervals')
    repo = Path(subprocess.check_output(['git', 'rev-parse', '--show-toplevel'], text=True).strip()).resolve()
    output = arguments.output.resolve()
    if output.exists() or output == repo or output.is_relative_to(repo):
        raise ValueError('Choose a new evidence directory outside the workspace')
    expected = identity()
    output.mkdir(parents=True)
    source = Path(__file__).read_bytes()
    (output / 'sampler-source.py').write_bytes(source)
    report = {'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'runtime': expected, 'productionChanged': False,
              'attached': False, 'gcRequested': False, 'samplerSha256': hashlib.sha256(source).hexdigest(), 'complete': False,
              'limitations': ['Shared counters are a point-in-time observation, not a heap census or retained-after-GC proof',
                              'Heap committed memory is distinct from process RSS and cgroup memory',
                              'Compilation elapsed counters do not measure compiler CPU; old receipts without these counters are not backfilled',
                              'VM properties/credentials are excluded; only reviewed memory flags are retained'], 'samples': []}
    started = time.monotonic()
    try:
        while True:
            if identity() != expected:
                raise RuntimeError('Backend runtime or quota changed during observation')
            raw = subprocess.check_output(['docker', 'exec', expected['id'], 'cat', PERF_PATH], timeout=15)
            selected = parse_perf(raw)
            summary = memory_summary(selected)
            elapsed = time.monotonic() - started
            sample = {'elapsedSeconds': elapsed, 'observedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'memory': summary,
                      'selectedCounters': selected}
            report['samples'].append(sample)
            print(json.dumps({'elapsedSeconds': round(elapsed, 1), 'memory': summary}), flush=True)
            (output / 'result.json').write_text(json.dumps(report, indent=2) + '\n')
            if elapsed >= arguments.duration:
                break
            time.sleep(max(0, min(arguments.interval * len(report['samples']), arguments.duration) - elapsed))
        report['complete'] = identity() == expected
    finally:
        report['finishedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        (output / 'result.json').write_text(json.dumps(report, indent=2) + '\n')
    if not report['complete']:
        raise RuntimeError('Shared-counter observation is incomplete')


if __name__ == '__main__':
    main()
