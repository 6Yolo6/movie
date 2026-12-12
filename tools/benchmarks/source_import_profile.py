"""Attribute cached source import costs without network, accounts, application requests or production mounts."""
import hashlib
import importlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time


STAGES = ('empty', 'requests', 'pymysql', 'minio', 'source')
SOURCE = Path('/app/gying_crawler.py')
RUNTIME = Path('/app/service_activity.py')


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def snapshot():
    counters = {}
    for line in Path('/proc/self/status').read_text().splitlines():
        name, separator, value = line.partition(':')
        if name in ('VmRSS', 'VmHWM'):
            counters[name] = int(value.strip().split()[0]) * 1024
    if set(counters) != {'VmRSS', 'VmHWM'}:
        raise ValueError('Required process memory counters are unavailable')
    return counters


def child(stage):
    started = time.perf_counter_ns()
    cpu = time.process_time_ns()
    before = snapshot()
    modules_before = set(sys.modules)
    versions = {}
    if stage in ('requests', 'pymysql', 'minio'):
        module = importlib.import_module(stage)
        versions[stage] = str(getattr(module, '__version__', 'undeclared'))
    if stage == 'source':
        sys.path.insert(0, '/app')
        module = importlib.import_module('gying_crawler')
        if sha(SOURCE) != os.environ['FIXTURE_SOURCE_SHA256'] or sha(RUNTIME) != os.environ['FIXTURE_ACTIVITY_SHA256']:
            raise ValueError('The actual cached source bytes changed')
        for name in ('_SITE_SESSION', '_IMAGE_SESSION', '_MINIO_CLIENT'):
            if getattr(module, name) is not None:
                raise ValueError('Import created a live external client')
        for name in ('requests', 'pymysql', 'minio'):
            versions[name] = str(getattr(sys.modules[name], '__version__', 'undeclared'))
    elapsed = time.perf_counter_ns() - started
    cpu = time.process_time_ns() - cpu
    after = snapshot()
    modules = sorted(set(sys.modules) - modules_before)
    roots = {}
    for name in modules:
        root = name.split('.')[0]
        roots[root] = roots.get(root, 0) + 1
    return dict(stage=stage, elapsedNs=elapsed, processCpuNs=cpu, before=before, after=after,
        importedModuleCount=len(modules), importedModuleRoots=roots, versions=versions,
        externalClientsCreated=False, productionReady=False)


def main():
    if len(sys.argv) == 3 and sys.argv[1] == '--child' and sys.argv[2] in STAGES:
        print(json.dumps(child(sys.argv[2]), sort_keys=True))
        return 0
    if len(sys.argv) != 1 or sha(SOURCE) != os.environ['FIXTURE_SOURCE_SHA256'] or sha(RUNTIME) != os.environ['FIXTURE_ACTIVITY_SHA256']:
        raise ValueError('Use the exact isolated source image and protocol')
    results = []
    for stage in STAGES:
        result = subprocess.run([sys.executable, __file__, '--child', stage], capture_output=True, timeout=30)
        if result.returncode or result.stderr or len(result.stdout) > 64 * 1024:
            raise ValueError('A bounded isolated import stage failed')
        row = json.loads(result.stdout)
        if row['stage'] != stage or row['productionReady'] is not False:
            raise ValueError('An import stage returned an unexpected result')
        results.append(row)
    report = dict(schema=1, python=sys.version.split()[0], stages=results,
        sourceSha256=sha(SOURCE), activitySha256=sha(RUNTIME), workerSha256=sha(Path(__file__)),
        network='none', applicationRequests=0, accountOrCredentialFilesRead=False,
        productionReady=False, limitations=['Separate fresh child processes; import deltas overlap and cannot be added',
            'One bounded attribution pass, not a paired latency/CPU or production memory-saving gate',
            'Deferred imports would not save warmed memory once the feature is used; sessions are untouched'])
    Path('/results/result.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(dict(stages=len(results), productionReady=False)))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
