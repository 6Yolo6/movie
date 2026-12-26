"""Plan-first, bounded AB/BA/AB SQL screening using cached images and frozen public data."""
import argparse
import datetime as dt
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import shutil
import subprocess
import time
import uuid


ROOT = Path(__file__).resolve().parents[2]


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


FIXTURE = module('catalog_cost_fixture', ROOT / 'tools/tests/query_boundaries_mysql.py')
WORKER = module('catalog_cost_worker', ROOT / 'tools/benchmarks/catalog_revision_worker.py')
require = FIXTURE.require


def fingerprint(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def identity(docker, name):
    template = '{"id":{{json .Id}},"image":{{json .Image}},"started":{{json .State.StartedAt}},"memory":{{json .HostConfig.Memory}},"cpus":{{json .HostConfig.NanoCpus}}}'
    return json.loads(docker.call(['container', 'inspect', '--format', template, name]).stdout)


def counters(docker, identifier, run_id):
    FIXTURE.own_container(docker.inspect(identifier), identifier, run_id)
    raw = docker.call(['exec', identifier, 'sh', '-ec', "cat /sys/fs/cgroup/cpu.stat; printf '\nMEMORY\n'; cat /sys/fs/cgroup/memory.current /sys/fs/cgroup/memory.peak; printf '\nEVENTS\n'; cat /sys/fs/cgroup/memory.events"]).stdout
    cpu, remaining = raw.split('\nMEMORY\n', 1)
    memory, events = remaining.split('\nEVENTS\n', 1)
    return {'cpuUsec': int(dict(line.split() for line in cpu.splitlines())['usage_usec']),
            'memoryCurrent': int(memory.splitlines()[0]), 'memoryPeak': int(memory.splitlines()[1]),
            'memoryEvents': {key: int(value) for key, value in (line.split() for line in events.splitlines())}}


def compare(old, new):
    pairs = {}
    for case in (*WORKER.READ_CASES, *WORKER.WRITE_CASES):
        before, after = old['cases'][case], new['cases'][case]
        old_cpu, new_cpu = before['cpuMillisPerSuccess'], after['cpuMillisPerSuccess']
        tolerance = max(2.0, before['p95Millis'] * .05)
        pairs[case] = {'legacyCpuMillis': old_cpu, 'revisionCpuMillis': new_cpu,
                       'cpuReductionPercent': (1 - new_cpu / old_cpu) * 100,
                       'legacyP95Millis': before['p95Millis'], 'revisionP95Millis': after['p95Millis'],
                       'p95ToleranceMillis': tolerance,
                       'latencyPassed': after['p95Millis'] <= before['p95Millis'] + tolerance}
    write_extra = max(max(0.0, pairs[case]['revisionCpuMillis'] - pairs[case]['legacyCpuMillis'])
                      / (2 if case.endswith('insert-delete') else 1) for case in WORKER.WRITE_CASES)
    break_even = {case: max(0.0, pairs[case]['legacyCpuMillis'] - pairs[case]['revisionCpuMillis']) / write_extra
                  if write_extra > 0 else None for case in WORKER.READ_CASES}
    full_refresh_cpu = new['cases']['full-refresh']['cpuMillisPerSuccess']
    refresh_break_even = {case: max(0.0, pairs[case]['legacyCpuMillis'] - pairs[case]['revisionCpuMillis']) / full_refresh_cpu
                          for case in WORKER.READ_CASES}
    return {'cases': pairs, 'worstExtraCpuMillisPerWrittenRow': write_extra,
            'writeOnlyBreakEvenWrittenRowsPerActiveMinute': break_even,
            'additionalFullRefreshesPerActiveMinuteUpperBound': refresh_break_even,
            'fullRefreshCpuMillis': full_refresh_cpu,
            'netCostProven': False,
            'netCostLimitations': ['Write-only break-even excludes source loading, Java decoding, allocation and index rebuild',
                                  'Refresh bound assumes zero legacy extra refresh and no additional write CPU; it is an upper bound, not net benefit',
                                  'This prototype also advances versions for changes to fields absent from the shared view',
                                  'Real active check, write and invalidation rates must be measured before application admission'],
            'readScreenPassed': all(pairs[case]['revisionCpuMillis'] <= pairs[case]['legacyCpuMillis'] * .8 and pairs[case]['latencyPassed']
                                    for case in WORKER.READ_CASES),
            'writeLatencyScreenPassed': all(pairs[case]['latencyPassed'] for case in WORKER.WRITE_CASES),
            'sourceDigestsEqual': all(old[key]['sourceDigest'] == new[key]['sourceDigest']
                                     and old[key]['resourceDigest'] == new[key]['resourceDigest'] for key in ('before', 'after'))}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--catalog', type=Path, required=True)
    parser.add_argument('--catalog-sha256', required=True)
    parser.add_argument('--schema', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--run', action='store_true')
    parser.add_argument('--smoke', action='store_true')
    args = parser.parse_args()
    require(re.fullmatch('[0-9a-f]{64}', args.catalog_sha256), 'An explicit frozen catalog hash is required')
    catalog = args.catalog.resolve(strict=True)
    require(catalog.stat().st_size <= 64 * 1024 ** 2 and fingerprint(catalog) == args.catalog_sha256, 'Frozen catalog differs or exceeds budget')
    schema_path = args.schema.resolve(strict=True)
    require(schema_path.stat().st_size <= 2 * 1024 ** 2, 'Unbounded schema')
    schema = json.loads(schema_path.read_text(encoding='utf-8'))
    selected = [table for table in schema['tables'] if table['name'] in ('movie_metadata', 'resource_link', 'movie_merge_alias')]
    require(len(selected) == 3 and len({table['name'] for table in selected}) == 3, 'The three observed tables are required')
    docker = FIXTURE.Docker(shutil.which('docker') or 'docker')
    production = {name: identity(docker, name) for name in ('gying-movie-backend-1', 'gying-movie-gying-source-1')}
    images = {'mysql': docker.call(['image', 'inspect', 'mysql:8.0', '--format', '{{.Id}}']).stdout.strip(),
              'worker': production['gying-movie-gying-source-1']['image']}
    require(all(re.fullmatch('sha256:[0-9a-f]{64}', image) for image in images.values()), 'Cached immutable images are required')
    worker_env = json.loads(docker.call(['image', 'inspect', images['worker'], '--format', '{{json .Config.Env}}']).stdout)
    require(not any(re.search(r'PASSWORD|SECRET|COOKIE|TOKEN|API_KEY', item.split('=', 1)[0], re.I)
                    and item.split('=', 1)[-1] for item in worker_env or []), 'Worker image contains a private environment value')
    sources = {'worker.py': ROOT / 'tools/benchmarks/catalog_revision_worker.py',
               'full_backend_heap_worker.py': ROOT / 'tools/benchmarks/full_backend_heap_worker.py',
               'guards.sql': ROOT / 'backend/src/main/resources/db/migration_movie_duplicate_merge_triggers.sql',
               'revision.sql': ROOT / 'backend/src/main/resources/db/migration_catalog_revision.sql'}
    fingerprints = {name: fingerprint(path) for name, path in sources.items()}
    fingerprints.update({'driver': fingerprint(Path(__file__)), 'fixtureHarness': fingerprint(Path(FIXTURE.__file__)),
                         'catalog': fingerprint(catalog), 'sourceSchema': fingerprint(schema_path)})
    protocol = {'schemaVersion': 2, 'mode': 'smoke' if args.smoke else 'screen',
                'order': [['legacy', 'revision']] if args.smoke else [['legacy', 'revision'], ['revision', 'legacy'], ['legacy', 'revision']],
                'samplesPerCase': 20 if args.smoke else 1000, 'fullRefreshSamples': 2 if args.smoke else 20,
                'cases': list(WORKER.CASES), 'readOperationsPerMinute': WORKER.READ_CASES,
                'resources': {'mysqlMemoryBytes': 768 * 1024 ** 2, 'workerMemoryBytes': 256 * 1024 ** 2,
                              'dataTmpfsBytes': 512 * 1024 ** 2, 'workerCpu': 1, 'mysqlCpu': 1},
                'durability': {'binlog': 'ROW/FULL', 'syncBinlog': 1, 'flushAtCommit': 1},
                'gates': {'readCpuReductionPercent': 20, 'p95Tolerance': 'max(2ms,legacy*5%)',
                          'failures': 0, 'oomEvents': 0, 'sourceAndResourceDigests': 'equal per pair'},
                'images': images, 'sourceFingerprints': fingerprints, 'sourceDatabaseVersion': schema['version'],
                'hostPorts': [], 'productionMounts': [], 'productionNetwork': False,
                'productionReady': False, 'limitations': ['SQL screening is not HTTP/Java/production P95 or capacity',
                    'Linux cached MySQL differs from production Windows 8.0.28',
                    'Synthetic resources and writes cannot establish real daily write frequency',
                    'Trigger/DDL recovery, crash recovery and complete merge workflow remain unverified',
                    'Legacy consumers use 30-second search and 60-second AI/Research TTLs; shared checks use a 30-second cadence and conservatively assume independently staggered active consumers',
                    'Tmpfs cannot measure physical fsync latency; redo/binlog byte deltas measure logical write amplification only',
                    'Measured PID CPU includes MySQL background work; cgroup diagnostics include warmup and snapshot overhead; no CPU is subtracted',
                    'Table file allocation and tmpfs are not host VHDX physical savings']}
    print(json.dumps(protocol, ensure_ascii=False, indent=2), flush=True)
    if not args.run:
        return 0
    output = args.output.resolve()
    require(not output.exists(), 'Refusing to overwrite previous evidence')
    output.mkdir(parents=True)
    (output / 'protocol.json').write_text(json.dumps(protocol, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    for name, path in sources.items():
        shutil.copyfile(path, output / name)
    shutil.copyfile(Path(__file__), output / 'source-driver.py')
    shutil.copyfile(Path(FIXTURE.__file__), output / 'source-fixture.py')
    shutil.copyfile(schema_path, output / 'source-schema.json')
    shutil.copyfile(catalog, output / 'catalog.json')
    schema['tables'] = selected
    schema['triggers'] = []
    (output / 'schema.json').write_text(json.dumps(schema, ensure_ascii=False) + '\n', encoding='utf-8')
    result = {'protocolSha256': fingerprint(output / 'protocol.json'), 'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(),
              'productionIdentity': production, 'productionChanged': None, 'arms': [], 'pairs': [], 'cleanup': [], 'productionReady': False}
    exit_code = 1
    try:
        for pair_index, modes in enumerate(protocol['order'], 1):
            arms = {}
            for mode in modes:
                run_id = uuid.uuid4().hex[:12]
                created = []
                common = ['--pull', 'never', '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
                          '--label', FIXTURE.LABEL + '=' + FIXTURE.KIND, '--label', FIXTURE.RUN_LABEL + '=' + run_id]
                try:
                    mysql = docker.create([*common, '--name', 'catalog-cost-mysql-' + run_id, '--hostname', FIXTURE.MYSQL_HOSTNAME,
                        '--network', 'none', '--user', '999:999', '--memory', '768m', '--cpus', '1', '--pids-limit', '256',
                        '--tmpfs', '/var/lib/mysql:rw,noexec,nosuid,size=512m,uid=999,gid=999',
                        '--tmpfs', '/var/run/mysqld:rw,noexec,nosuid,size=16m,uid=999,gid=999', '--tmpfs', '/tmp:rw,noexec,nosuid,size=64m,mode=1777',
                        '--env', 'MYSQL_ALLOW_EMPTY_PASSWORD=yes', '--env', 'MYSQL_INITDB_SKIP_TZINFO=1',
                        '--env', 'MYSQL_DATABASE=query_boundary_fixture_' + run_id, '--env', 'TZ=Asia/Shanghai', images['mysql'],
                        '--mysqlx=OFF', '--innodb-buffer-pool-size=64M', '--innodb-lock-wait-timeout=5',
                        '--log-bin=/var/lib/mysql/fixture-bin', '--binlog-format=ROW', '--binlog-row-image=FULL',
                        '--sync-binlog=1', '--innodb-flush-log-at-trx-commit=1', '--tmpdir=/var/lib/mysql',
                        '--character-set-server=' + schema['charset'], '--collation-server=' + schema['collation'], '--sql-mode=' + schema['sqlMode']])
                    created.append(mysql)
                    facts = docker.inspect(mysql)
                    FIXTURE.own_container(facts, mysql, run_id)
                    require(facts['network'] == 'none' and not facts['ports'] and facts['readonly'] and facts['user'] == '999:999'
                            and not facts['privileged'] and not any(mount['Type'] in ('volume', 'bind') for mount in facts['mounts']), 'MySQL isolation failed')
                    docker.call(['start', mysql])
                    for _ in range(100):
                        ping = docker.call(['exec', mysql, 'mysqladmin', '-h127.0.0.1', '-uroot', 'ping'], check=False, timeout=8)
                        if ping.returncode == 0:
                            break
                        time.sleep(1)
                    else:
                        raise RuntimeError('Fixture MySQL did not become ready')
                    docker.call(['exec', '-i', mysql, 'mysql', '-h127.0.0.1', '-uroot', 'query_boundary_fixture_' + run_id],
                                input_text="CREATE TABLE fixture_marker(run_id CHAR(12) PRIMARY KEY); INSERT INTO fixture_marker VALUES ('" + run_id + "');")
                    mounts = [argument for name in (*sources, 'catalog.json', 'schema.json')
                              for argument in ('--mount', 'type=bind,source=' + str(output / name) + ',target=/' + name + ',readonly')]
                    runner = docker.create([*common, '--name', 'catalog-cost-worker-' + run_id, '--network', 'container:' + mysql, '--pid', 'container:' + mysql,
                        '--user', '10001:10001', '--memory', '256m', '--cpus', '1', '--pids-limit', '64',
                        '--tmpfs', '/tmp:rw,noexec,nosuid,size=16m,mode=1777', *mounts,
                        '--env', 'GYING_CATALOG_COST_FIXTURE=network-none-tmpfs', '--env', 'PYTHONDONTWRITEBYTECODE=1',
                        '--env', 'TZ=Asia/Shanghai', '--entrypoint', 'python', images['worker'], '-c', 'import time; time.sleep(3600)'])
                    created.append(runner)
                    facts = docker.inspect(runner)
                    FIXTURE.own_container(facts, runner, run_id)
                    require(facts['network'] == 'container:' + mysql and not facts['ports'] and facts['readonly'] and facts['user'] == '10001:10001'
                            and not facts['privileged'] and len(facts['mounts']) == len(sources) + 2 and all(not mount['RW'] for mount in facts['mounts']), 'Worker isolation failed')
                    require(docker.call(['inspect', '--format', '{{.HostConfig.PidMode}}', runner]).stdout.strip() == 'container:' + mysql,
                            'Worker PID namespace differs from fixture MySQL')
                    docker.call(['start', runner])

                    def action(name, case=None, count=None):
                        FIXTURE.own_container(docker.inspect(runner), runner, run_id)
                        command = ['exec', runner, 'python', '/worker.py', '--run-id', run_id, '--mode', mode, '--action', name]
                        if case is not None:
                            command += ['--case', case, '--count', str(count)]
                        response = docker.call(command, timeout=900, check=False)
                        if response.returncode:
                            error_path = output / ('worker-' + run_id + '-' + name + ('-' + case if case else '') + '.stderr.txt')
                            error_path.write_text(response.stderr[-65536:], encoding='utf-8')
                            raise RuntimeError('Isolated worker failed; see ' + str(error_path))
                        return json.loads(response.stdout)

                    arm = {'pair': pair_index, 'mode': mode, 'runId': run_id, 'mysqlId': mysql, 'workerId': runner,
                           'seed': action('seed'), 'before': action('audit'), 'cases': {}}
                    result['arms'].append(arm)
                    for case in WORKER.CASES:
                        before = counters(docker, mysql, run_id)
                        measured = action('measure', case, protocol['fullRefreshSamples'] if case == 'full-refresh' else protocol['samplesPerCase'])
                        after = counters(docker, mysql, run_id)
                        require(after['cpuUsec'] >= before['cpuUsec'] and after['memoryEvents'].get('oom', 0) == 0
                                and after['memoryEvents'].get('oom_kill', 0) == 0, 'Counter/OOM gate failed')
                        measured['mysqlCgroupBefore'], measured['mysqlCgroupAfter'] = before, after
                        measured['cpuMillisPerSuccess'] = (measured['mysqlProcessCpuMillis']
                                                          + measured['workerProcessCpuMillis']) / measured['successes']
                        arm['cases'][case] = measured
                        print(json.dumps({'pair': pair_index, 'mode': mode, 'case': case, 'successes': measured['successes'],
                                          'cpuMillisPerSuccess': measured['cpuMillisPerSuccess'], 'p95Millis': measured['p95Millis']}), flush=True)
                    arm['after'] = action('audit')
                    if mode == 'revision':
                        writes = 50 + protocol['samplesPerCase']
                        expected = {'movie_revision': str(WORKER.ROWS + 3 * writes),
                                    'resource_revision': str(WORKER.RESOURCES + 3 * writes),
                                    'ledgerRows': {'1': WORKER.ROWS + writes, '2': WORKER.RESOURCES + writes}}
                        require(arm['after']['revision'] == expected, 'Measured writes or deletion tombstones lost revisions')
                    arm['workerFinal'] = counters(docker, runner, run_id)
                    require(arm['workerFinal']['memoryEvents'].get('oom', 0) == 0
                            and arm['workerFinal']['memoryEvents'].get('oom_kill', 0) == 0, 'Worker OOM gate failed')
                    arms[mode] = arm
                finally:
                    cleanup_failed = False
                    for identifier in reversed(created):
                        try:
                            docker.cleanup(identifier, run_id)
                            result['cleanup'].append({'id': identifier, 'removed': True})
                        except Exception as error:
                            cleanup_failed = True
                            result['cleanup'].append({'id': identifier, 'removed': False, 'error': type(error).__name__})
                    (output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
                    require(not cleanup_failed, 'Fixture cleanup incomplete; inspect recorded container IDs')
            comparison = compare(arms['legacy'], arms['revision'])
            result['pairs'].append(comparison)
        current = {name: identity(docker, name) for name in production}
        result['productionChanged'] = current != production
        require(not result['productionChanged'], 'Production identity changed during isolation')
        require(all(fingerprint(path) == fingerprints[name] for name, path in sources.items())
                and fingerprint(catalog) == fingerprints['catalog'] and fingerprint(schema_path) == fingerprints['sourceSchema']
                and fingerprint(Path(__file__)) == fingerprints['driver']
                and fingerprint(Path(FIXTURE.__file__)) == fingerprints['fixtureHarness'], 'Frozen source changed')
        require(all(pair['sourceDigestsEqual'] for pair in result['pairs']), 'Source equivalence failed')
        result['screenPassed'] = not args.smoke and len(result['pairs']) == 3 and all(pair['readScreenPassed']
                                                                                   and pair['writeLatencyScreenPassed'] for pair in result['pairs'])
        result['netCostProven'] = False
        result['decision'] = 'eligible-for-net-cost-and-application-review' if result['screenPassed'] else 'smoke-only' if args.smoke else 'screen-rejected'
        exit_code = 0
    except Exception as error:
        result['error'] = str(error) if isinstance(error, (RuntimeError, ValueError)) else type(error).__name__
    finally:
        try:
            current = {name: identity(docker, name) for name in production}
            result['productionChanged'] = current != production
            result['productionIdentityReverified'] = True
            if result['productionChanged']:
                exit_code = 1
                result['error'] = 'Production identity changed during isolation'
        except Exception as error:
            exit_code = 1
            result['productionIdentityReverified'] = False
            result['productionIdentityError'] = type(error).__name__
        result['exit'] = exit_code
        result['completedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        (output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        print(json.dumps({'result': str(output / 'result.json'), 'exit': exit_code, 'screenPassed': result.get('screenPassed'),
                          'decision': result.get('decision'), 'error': result.get('error'), 'cleanedContainers': len(result['cleanup'])}, ensure_ascii=False), flush=True)
    return exit_code


if __name__ == '__main__':
    raise SystemExit(main())
