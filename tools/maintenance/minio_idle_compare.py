"""Compare cached-image MinIO fixtures on native and 9P data/config mounts; production is never profiled."""
import argparse
import datetime as dt
import gzip
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import time
import uuid
import zipfile


KIND = 'minio-idle-comparison'


def command(arguments, timeout=120):
    observed = subprocess.run(arguments, capture_output=True, timeout=timeout)
    if observed.returncode:
        raise RuntimeError('MinIO fixture command failed: ' + arguments[0])
    return observed.stdout.decode('utf-8').strip()


def inspect(identifier):
    return json.loads(command(['docker', 'inspect', identifier]))[0]


def owned(identifier, run_id):
    facts = inspect(identifier)
    if facts['Id'] != identifier or facts['Config']['Labels'].get('com.gying.fixture') != KIND or facts['Config']['Labels'].get('com.gying.fixture.run') != run_id:
        raise RuntimeError('MinIO comparison fixture ownership differs')
    return facts


def module(path, name):
    specification = importlib.util.spec_from_file_location(name, path)
    loaded = importlib.util.module_from_spec(specification)
    specification.loader.exec_module(loaded)
    return loaded


def varint(data, position):
    value = shift = 0
    while position < len(data) and shift < 70:
        byte = data[position]
        position += 1
        value |= (byte & 127) << shift
        if not byte & 128:
            return value, position
        shift += 7
    raise ValueError('Invalid bounded pprof varint')


def fields(data):
    result = {}
    position = 0
    while position < len(data):
        tag, position = varint(data, position)
        number, wire = tag >> 3, tag & 7
        if not number:
            raise ValueError('Invalid pprof field')
        if wire == 0:
            value, position = varint(data, position)
        elif wire == 2:
            size, position = varint(data, position)
            if size > len(data) - position:
                raise ValueError('Truncated pprof field')
            value, position = data[position:position + size], position + size
        else:
            raise ValueError('Unsupported pprof wire format')
        result.setdefault(number, []).append(value)
    return result


def integers(values):
    result = []
    for value in values:
        if isinstance(value, int):
            result.append(value)
            continue
        position = 0
        while position < len(value):
            item, position = varint(value, position)
            result.append(item)
    return result


def profile_summary(archive):
    with zipfile.ZipFile(io.BytesIO(archive)) as bundle:
        entries = [entry for entry in bundle.infolist() if not entry.is_dir() and 'cpu' in entry.filename.lower()]
        if len(entries) != 1 or entries[0].file_size > 8 * 1024 * 1024:
            raise ValueError('Expected one bounded CPU profile in fixture archive')
        compressed = bundle.read(entries[0])
    if compressed.startswith(b'\x1f\x8b'):
        with gzip.GzipFile(fileobj=io.BytesIO(compressed)) as stream:
            payload = stream.read(16 * 1024 * 1024 + 1)
    else:
        payload = compressed
    if len(payload) > 16 * 1024 * 1024:
        raise ValueError('Expanded CPU profile exceeds budget')
    profile = fields(payload)
    strings = [value.decode('utf-8') for value in profile.get(6, [])]
    sample_types = [fields(value) for value in profile.get(1, [])]
    cpu_index = next((index for index, value in enumerate(sample_types) if strings[value[1][0]] == 'cpu' and strings[value[2][0]] == 'nanoseconds'), None)
    if cpu_index is None:
        raise ValueError('CPU nanosecond sample type is missing')
    functions = {}
    for raw in profile.get(5, []):
        function = fields(raw)
        functions[function[1][0]] = strings[function[2][0]]
    locations = {}
    for raw in profile.get(4, []):
        location = fields(raw)
        locations[location[1][0]] = [functions[fields(line)[1][0]] for line in location.get(4, [])]
    flat, inclusive, total = {}, {}, 0
    for raw in profile.get(2, []):
        sample = fields(raw)
        values = integers(sample.get(2, []))
        weight = values[cpu_index]
        stack = [name for identifier in integers(sample.get(1, [])) for name in locations[identifier]]
        total += weight
        if stack:
            flat[stack[0]] = flat.get(stack[0], 0) + weight
        for name in set(stack):
            inclusive[name] = inclusive.get(name, 0) + weight
    def top(values):
        return [{'function': name, 'cpuSeconds': value / 1e9, 'samplePercent': value / total * 100 if total else 0}
                for name, value in sorted(values.items(), key=lambda row: row[1], reverse=True)[:15]]
    return {'profileFile': entries[0].filename, 'sampledCpuSeconds': total / 1e9,
            'durationSeconds': profile.get(10, [0])[0] / 1e9, 'samples': len(profile.get(2, [])),
            'topFlat': top(flat), 'topInclusive': top(inclusive)}


def remove_owned_directory(path, parent, run_id):
    target, root = path.resolve(strict=True), parent.resolve(strict=True)
    marker = parent / (path.name + '.owner')
    if target.parent != root or path.is_symlink() or marker.read_text() != run_id or path.name not in ('data', 'config'):
        raise RuntimeError('Refusing to remove unowned fixture data')
    shutil.rmtree(target)


def bounded_wait(seconds):
    remaining = seconds
    while remaining > 0:
        period = min(30, remaining)
        time.sleep(period)
        remaining -= period
        print(json.dumps({'fixtureWaitRemainingSeconds': remaining}), flush=True)


def full_copy_samples(rows):
    if not 25 <= len(rows) <= 30000 or sum(row['bytes'] for row in rows) > 2 * 1024 ** 3:
        raise ValueError('Full fixture copy exceeds its original-image budget')
    if len({row['key'] for row in rows}) != len(rows):
        raise ValueError('Full fixture keys must be unique')
    for row in rows:
        if not re.fullmatch(r'(?:mv|tv|ac|tmdb|manual)/(?:[a-z0-9_.-]+/)*[a-z0-9_.-]+\.(?:avif|webp|jpg|jpeg|png|gif)', row['key'], re.IGNORECASE):
            raise ValueError('Full fixture copy must remain in reviewed public namespaces')
        if any(part in ('.', '..') for part in row['key'].split('/')) or type(row['bytes']) is not int or not 0 < row['bytes'] <= 64 * 1024 * 1024:
            raise ValueError('Full fixture key or object budget differs')
    return sorted(rows, key=lambda row: row['key'])


def ensure_fixture_space(free_bytes):
    if free_bytes < 2 * 1024 ** 3 + 64 * 1024 * 1024:
        raise RuntimeError('Existing fixture filesystem cannot fit the fixed 2 GiB data and diagnostic reserve')


def compare_scan_work(runs):
    by_mode = {row['mode']: row for row in runs}
    if len(runs) != 2 or set(by_mode) != {'native', '9p'} or any(not row.get('scanner', {}).get('complete') for row in runs):
        return {'comparable': False, 'reason': 'both complete scanner modes are required', 'migrationAdmitted': False}
    old, new = by_mode['9p']['scanner'], by_mode['native']['scanner']
    work_names = ('bucketsStarted', 'bucketsFinished', 'directories', 'objects', 'versions')
    matched = all(old['work'][name] == new['work'][name] for name in work_names)
    ratio = old['work']['cpuSeconds'] / new['work']['cpuSeconds'] if min(old['work']['cpuSeconds'], new['work']['cpuSeconds']) >= .1 else None
    return {'comparable': matched, 'workCountsEqual': matched, 'cpuRatio9pOverNative': ratio if matched else None,
            'baselineCpuSeconds': old['work']['cpuSeconds'], 'nativeCpuSeconds': new['work']['cpuSeconds'],
            'migrationAdmitted': False, 'limitations': ['One fresh-cache pair is not production attribution or a migration gate']}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--copy', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--idle-seconds', type=int, default=60)
    parser.add_argument('--profile-seconds', type=int, default=30)
    parser.add_argument('--full-copy', action='store_true', help='Use the original verified manifest up to 30,000 objects/2 GiB; fixtures are sequential and removed after each mode')
    parser.add_argument('--scanner-cycles', type=int, choices=(0, 1, 2), default=0)
    parser.add_argument('--scanner-seconds', type=int, default=1800)
    parser.add_argument('--mode', choices=('native', '9p'), action='append')
    arguments = parser.parse_args()
    if not 30 <= arguments.idle_seconds <= 120 or not 5 <= arguments.profile_seconds <= 60:
        parser.error('Keep fixture idle/profile windows bounded')
    modes = arguments.mode or ['native', '9p']
    if len(set(modes)) != len(modes) or not 60 <= arguments.scanner_seconds <= 1800:
        parser.error('Select each fixture mode once and keep scanner observation within thirty minutes')
    if arguments.scanner_cycles and not arguments.full_copy:
        parser.error('Completed scanner work comparison requires the full verified object set')
    repo = Path(command(['git', 'rev-parse', '--show-toplevel'])).resolve()
    copy = arguments.copy.resolve(strict=True)
    receipt = json.loads((copy / 'result.json').read_text())
    if receipt.get('complete') is not True or receipt.get('productionChanged') is not False or receipt.get('sourceReadOnly') is not True:
        raise ValueError('Completed original-image verification copy is required')
    copy_volume = receipt['verificationVolume']
    facts = json.loads(command(['docker', 'volume', 'inspect', copy_volume]))[0]
    if facts['Labels'].get('com.gying.fixture') != 'poster-verification-copy' or facts['Labels'].get('com.gying.fixture.run') != receipt['runId']:
        raise ValueError('Verification copy volume ownership differs')
    output = arguments.output.resolve()
    if output.exists() or output == repo or output.is_relative_to(repo):
        raise ValueError('Use a new fixture result directory outside the workspace')
    ancestor = output.parent
    while not ancestor.exists():
        ancestor = ancestor.parent
    ensure_fixture_space(shutil.disk_usage(ancestor).free)
    output.mkdir(parents=True)
    shadow = module(repo / 'tools/maintenance/poster_http_shadow.py', 'poster_shadow')
    sampler = module(repo / 'tools/maintenance/runtime_cost_sample.py', 'runtime_sampler')
    manifest_bytes = (copy / 'object-manifest.json').read_bytes()
    samples = full_copy_samples(json.loads(manifest_bytes)) if arguments.full_copy else shadow.choose_samples(json.loads(manifest_bytes), 80)
    if any(row['representation']['headers'] or '-' in row['representation']['etag'] for row in samples):
        raise ValueError('Extended source representations are outside this fixture')
    source_before = inspect('minio-server')
    images = {'minio': source_before['Image'], 'worker': inspect('gying-movie-gying-source-1')['Image']}
    probe_sources = {}
    for name, path in {'comparison': Path(__file__), 'worker': repo / 'tools/benchmarks/minio_idle_worker.py',
                       'sampler': repo / 'tools/maintenance/runtime_cost_sample.py'}.items():
        contents = path.read_bytes()
        (output / (name + '-source.py')).write_bytes(contents)
        probe_sources[name] = hashlib.sha256(contents).hexdigest()
    report = {'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'productionChanged': False, 'passed': False,
              'images': images, 'sampleObjects': len(samples), 'sampleBytes': sum(row['bytes'] for row in samples),
              'sourceCommit': command(['git', 'rev-parse', 'HEAD']), 'probeSources': probe_sources,
              'manifestSha256': hashlib.sha256(manifest_bytes).hexdigest(), 'fullCopy': arguments.full_copy,
              'fixtureExtraStorageBudgetBytes': 2 * 1024 ** 3, 'fixtureModesRunSequentially': True,
              'scannerCycles': arguments.scanner_cycles, 'scannerBudgetSeconds': arguments.scanner_seconds,
              'fixtureModes': modes, 'migrationAdmitted': False,
              'limits': {'minioCpu': 1, 'minioMemoryBytes': 256 * 1024 * 1024, 'workerCpu': 1, 'workerMemoryBytes': 128 * 1024 * 1024},
              'limitations': ['Fresh fixtures with source original bytes, not a production CPU profile or completed migration',
                              'Data and config backing mounts change together; native G: and Windows E: backing are not identical physical storage',
                              'Matches legacy source root UID in isolated cap-dropped/read-only fixtures only; does not close production security risks',
                              'No source MinIO profiling; its API stops pre-existing profilers',
                              'Counter probes and profiling have overhead; no ratio is reliable near zero sampled CPU'], 'runs': []}
    (output / 'result.json').write_text(json.dumps(report, indent=2) + '\n')
    try:
        for mode in modes:
            run_id = uuid.uuid4().hex[:12]
            directory = output / mode
            directory.mkdir()
            (directory / 'samples.json').write_text(json.dumps(samples))
            shutil.copyfile(repo / 'tools/benchmarks/minio_idle_worker.py', directory / 'worker.py')
            network = KIND + '-' + run_id
            command(['docker', 'network', 'create', '--internal', '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id, network])
            created, volumes, directories = [], [], []
            outcome = {'mode': mode, 'runId': run_id}
            try:
                mounts = []
                for name, destination in (('data', '/data'), ('config', '/root/.minio')):
                    if mode == 'native':
                        volume = KIND + '-' + name + '-' + run_id
                        command(['docker', 'volume', 'create', '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id, volume])
                        volumes.append(volume)
                        mounts += ['--mount', 'type=volume,source=' + volume + ',target=' + destination]
                    else:
                        path = directory / name
                        path.mkdir()
                        (directory / (name + '.owner')).write_text(run_id)
                        directories.append(path)
                        mounts += ['--mount', 'type=bind,source=' + str(path) + ',target=' + destination]
                common = ['--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id,
                          '--pull', 'never', '--network', network, '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
                          '--cpus', '1', '--pids-limit', '128', '--tmpfs', '/tmp:rw,nosuid,size=16m,mode=1777']
                access, secret = 'fixture-profile-operator', secrets.token_hex(24)
                alias = 'fixture-minio-' + run_id
                metrics_options = ['--env', 'MINIO_PROMETHEUS_AUTH_TYPE=public'] if arguments.scanner_cycles else []
                origin = command(['docker', 'create', *common, '--user', '0:0', '--memory', '256m', '--network-alias', alias, *mounts, *metrics_options,
                                  '--env', 'MINIO_ROOT_USER=' + access, '--env', 'MINIO_ROOT_PASSWORD=' + secret,
                                  images['minio'], 'server', '/data', '--console-address', ':9001'])
                created.append(origin)
                owned(origin, run_id)
                command(['docker', 'start', origin])
                capacity = command(['docker', 'exec', origin, 'stat', '-f', '-c', '%a %S', '/data']).split()
                ensure_fixture_space(int(capacity[0]) * int(capacity[1]))
                def worker(kind):
                    process_options = ['--pid', 'container:' + origin] if kind == 'scan' else []
                    container = command(['docker', 'create', *common, '--user', '0:0' if kind == 'scan' else '10001:10001', '--memory', '128m', *process_options,
                                         '--mount', 'type=bind,source=' + str(directory) + ',target=/work',
                                         '--mount', 'type=bind,source=' + str(repo / 'crawler') + ',target=/workspace/crawler,readonly',
                                         '--mount', 'type=volume,source=' + copy_volume + ',target=/poster-copy', '--workdir', '/workspace',
                                         '--env', 'PYTHONPATH=/workspace', '--env', 'COPY_RUN_ID=' + receipt['runId'],
                                         '--env', 'FIXTURE_ENDPOINT=' + alias + ':9000', '--env', 'FIXTURE_ACCESS=' + access,
                                         '--env', 'FIXTURE_SECRET=' + secret,
                                         '--env', 'FIXTURE_FULL_COPY=' + ('true' if arguments.full_copy else 'false'),
                                         '--env', 'FIXTURE_SCANNER_CYCLES=' + str(arguments.scanner_cycles),
                                         '--env', 'FIXTURE_SCANNER_SECONDS=' + str(arguments.scanner_seconds),
                                         images['worker'], 'python', '/work/worker.py', kind, str(arguments.profile_seconds)])
                    created.append(container)
                    worker_facts = owned(container, run_id)
                    if kind == 'scan' and worker_facts['HostConfig'].get('PidMode') != 'container:' + origin:
                        raise RuntimeError('Scanner worker does not share the owned MinIO PID namespace')
                    command(['docker', 'start', container])
                    started = time.monotonic()
                    while owned(container, run_id)['State']['Running']:
                        if time.monotonic() - started > (arguments.scanner_seconds + 30 if kind == 'scan' else 1800):
                            raise RuntimeError('Fixture worker exceeded its 30 minute bound')
                        time.sleep(5)
                        print(json.dumps({'mode': mode, 'worker': kind, 'elapsedSeconds': round(time.monotonic() - started, 1)}), flush=True)
                    if owned(container, run_id)['State']['ExitCode'] != 0:
                        failure_path = directory / (kind + '-failure.json')
                        if failure_path.is_file() and failure_path.stat().st_size <= 65536:
                            outcome['workerFailure'] = json.loads(failure_path.read_text())
                        raise RuntimeError('Isolated MinIO worker failed')
                    return json.loads((directory / (kind + '-result.json')).read_text())
                if arguments.scanner_cycles:
                    outcome['metricContract'] = worker('metrics')
                outcome['prepared'] = worker('prepare')
                outcome['dataFilesystem'] = command(['docker', 'exec', origin, 'stat', '-f', '-c', '%T', '/data'])
                outcome['configFilesystem'] = command(['docker', 'exec', origin, 'stat', '-f', '-c', '%T', '/root/.minio'])
                if (outcome['dataFilesystem'] in ('v9fs', '9p')) != (mode == '9p'):
                    raise ValueError('Fixture mount filesystem differs from the requested comparison')
                if arguments.scanner_cycles:
                    outcome['scanner'] = worker('scan')
                    if not outcome['scanner']['complete']:
                        raise RuntimeError('Scanner did not complete the requested work within its frozen budget')
                else:
                    bounded_wait(10)
                    before = sampler.parse_counters(command(['docker', 'exec', origin, '/bin/sh', '-c', sampler.READ_COUNTERS]))
                    before['monotonic'] = time.monotonic()
                    bounded_wait(arguments.idle_seconds)
                    after = sampler.parse_counters(command(['docker', 'exec', origin, '/bin/sh', '-c', sampler.READ_COUNTERS]))
                    after['monotonic'] = time.monotonic()
                    outcome['idle'] = sampler.window(before, after)
                    outcome['processReadBytes'] = after['processIo']['read_bytes'] - before['processIo']['read_bytes']
                    outcome['processWriteBytes'] = after['processIo']['write_bytes'] - before['processIo']['write_bytes']
                    outcome['before'], outcome['after'] = before, after
                    outcome['profiling'] = worker('profile')
                    outcome['cpuProfile'] = profile_summary((directory / 'profile.zip').read_bytes())
                if hashlib.sha256((copy / 'object-manifest.json').read_bytes()).hexdigest() != report['manifestSha256']:
                    raise RuntimeError('Verification manifest changed during isolated comparison')
                outcome['passed'] = True
                print(json.dumps({'mode': mode, 'filesystem': outcome['dataFilesystem'],
                                  'scannerComplete': outcome.get('scanner', {}).get('complete'),
                                  'idle': outcome.get('idle'), 'profile': outcome.get('cpuProfile')}), flush=True)
            finally:
                for identifier in reversed(created):
                    facts = owned(identifier, run_id)
                    if facts['State']['Running']:
                        command(['docker', 'stop', '--time', '5', identifier])
                    command(['docker', 'rm', identifier])
                for volume in volumes:
                    facts = json.loads(command(['docker', 'volume', 'inspect', volume]))[0]
                    if facts['Name'] != volume or facts['Labels'].get('com.gying.fixture') != KIND or facts['Labels'].get('com.gying.fixture.run') != run_id:
                        raise RuntimeError('Refusing to remove unowned native fixture volume')
                    command(['docker', 'volume', 'rm', volume])
                for path in directories:
                    remove_owned_directory(path, directory, run_id)
                facts = json.loads(command(['docker', 'network', 'inspect', network]))[0]
                if facts['Name'] != network or facts['Labels'].get('com.gying.fixture') != KIND or facts['Labels'].get('com.gying.fixture.run') != run_id:
                    raise RuntimeError('Refusing to remove unowned fixture network')
                command(['docker', 'network', 'rm', network])
                outcome['fixturesRemoved'] = True
                report['runs'].append(outcome)
        current = inspect('minio-server')
        report['sourceRuntimeUnchanged'] = all(source_before[key] == current[key] for key in ('Id', 'Image')) and source_before['State']['StartedAt'] == current['State']['StartedAt']
        report['passed'] = report['sourceRuntimeUnchanged'] and all(row['passed'] for row in report['runs'])
        if arguments.scanner_cycles:
            report['scannerComparison'] = compare_scan_work(report['runs'])
    except BaseException as failure:
        report['failureType'] = type(failure).__name__
        raise
    finally:
        try:
            current = inspect('minio-server')
            report['sourceRuntimeUnchanged'] = all(source_before[key] == current[key] for key in ('Id', 'Image')) and source_before['State']['StartedAt'] == current['State']['StartedAt']
            report['productionChanged'] = not report['sourceRuntimeUnchanged']
        except Exception:
            report['sourceRuntimeUnchanged'] = False
            report['productionChanged'] = None
        report['passed'] = report['passed'] and report['sourceRuntimeUnchanged']
        report['finishedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        (output / 'result.json').write_text(json.dumps(report, indent=2) + '\n')
        print(json.dumps({'output': str(output / 'result.json'), 'passed': report['passed'], 'productionChanged': report['productionChanged']}), flush=True)
    if not report['passed']:
        raise RuntimeError('MinIO fixture comparison failed its complete-run gate')


if __name__ == '__main__':
    main()
