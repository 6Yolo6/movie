"""Bounded full-backend heap comparison on isolated SQL/Redis/MinIO fixtures, using the live image."""
import argparse
import datetime as dt
import hashlib
import importlib.util
import json
import math
from pathlib import Path
import re
import secrets
import shutil
import statistics
import subprocess
import time
import uuid

from heap_policy_compare import policy_options
from jvm_cpu_accounting import READ_PROCESS_CPU, cpu_breakdown, parse_process_cpu
from jvm_memory_sample import FLAG as JVM_FLAG, memory_summary, parse_perf


KIND = 'full-backend-heap'
DOCKER = 'docker'
BACKEND = 'gying-movie-backend-1'
SOURCE = 'gying-movie-gying-source-1'
MINIO = 'minio-server'
JAR = '/app/movie-backend-0.0.1-SNAPSHOT.jar'
WORKER_SPEC = importlib.util.spec_from_file_location('full_backend_heap_protocol', Path(__file__).resolve().parents[1] / 'benchmarks/full_backend_heap_worker.py')
WORKER = importlib.util.module_from_spec(WORKER_SPEC)
WORKER_SPEC.loader.exec_module(WORKER)
SCHEMA_QUERY = '''import os,json,re,pymysql
database=os.environ['GYING_DB_NAME']
if not re.fullmatch('[A-Za-z0-9_]+',database): raise ValueError('Unexpected database name')
connection=pymysql.connect(host=os.environ['GYING_DB_HOST'],port=int(os.environ.get('GYING_DB_PORT','3306')),user=os.environ['GYING_DB_USER'],password=os.environ['GYING_DB_PASSWORD'],database=database,charset='utf8mb4',autocommit=False,cursorclass=pymysql.cursors.DictCursor)
with connection.cursor() as cursor:
 cursor.execute('SET SESSION TRANSACTION READ ONLY')
 cursor.execute('START TRANSACTION READ ONLY')
 cursor.execute('SELECT VERSION() AS version,@@sql_mode AS mode,@@character_set_database AS charset,@@collation_database AS collation')
 facts=cursor.fetchone()
 cursor.execute('SHOW FULL TABLES')
 names=[next(iter(row.values())) for row in cursor.fetchall() if list(row.values())[-1]=='BASE TABLE']
 if not 1<=len(names)<=100: raise ValueError('Unbounded schema')
 cursor.execute('SHOW GRANTS FOR CURRENT_USER()')
 trigger_grant=False
 for grant in cursor.fetchall():
  privileges,separator,remainder=str(next(iter(grant.values()))).upper().partition(' ON ')
  scope=remainder.partition(' TO ')[0].replace('`','')
  if separator and scope in (database.upper()+'.*','*.*') and ('ALL PRIVILEGES' in privileges or 'TRIGGER' in privileges.split('GRANT ',1)[-1].split(', ')):
   trigger_grant=True
 tables=[]
 for name in sorted(names):
  if not re.fullmatch('[A-Za-z0-9_]+',name): raise ValueError('Unexpected table name')
  cursor.execute('SHOW CREATE TABLE `'+name+'`')
  ddl=cursor.fetchone()['Create Table']
  ddl=re.sub(r' AUTO_INCREMENT=\d+','',ddl)
  tables.append(dict(name=name,ddl=ddl))
 cursor.execute('SHOW TRIGGERS')
 triggers=[]
 for row in cursor.fetchall():
  cursor.execute('SHOW CREATE TRIGGER `'+row['Trigger']+'`')
  ddl=cursor.fetchone()['SQL Original Statement']
  ddl=re.sub(r'^CREATE DEFINER=.*? TRIGGER ', 'CREATE TRIGGER ',ddl,count=1)
  ddl=ddl.replace('`'+database+'`.','')
  triggers.append(dict(name=row['Trigger'],ddl=ddl))
 triggers.sort(key=lambda item:item['name'])
 connection.rollback()
print(json.dumps(dict(version=facts['version'],sqlMode=facts['mode'],charset=facts['charset'],collation=facts['collation'],triggerGrantObserved=trigger_grant,tables=tables,triggers=triggers),ensure_ascii=False))
connection.close()
'''


def call(arguments, timeout=120, data=None):
    result = subprocess.run(arguments, input=data, capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError('Fixture command failed: ' + arguments[0] + '; exit=' + str(result.returncode))
    return result.stdout


def inspect(identifier):
    return json.loads(call([DOCKER, 'inspect', identifier]))[0]


def identity(facts):
    return {key: facts[key] for key in ('Id', 'Image')} | {'startedAt': facts['State']['StartedAt'],
            'memory': facts['HostConfig']['Memory'], 'nanoCpus': facts['HostConfig']['NanoCpus']}


def owned(identifier, run_id):
    if not re.fullmatch('[0-9a-f]{64}', identifier):
        raise RuntimeError('A complete fixture container ID is required')
    facts = inspect(identifier)
    labels = facts['Config']['Labels'] or {}
    if facts['Id'] != identifier or labels.get('com.gying.fixture') != KIND or labels.get('com.gying.fixture.run') != run_id:
        raise RuntimeError('Fixture ownership differs; refusing mutation/cleanup')
    if facts['HostConfig']['Privileged'] or facts['HostConfig']['PortBindings']:
        raise RuntimeError('Fixture must not be privileged or publish a host port')
    network = facts['HostConfig']['NetworkMode']
    if network != 'none':
        if network != 'full-heap-net-' + run_id:
            raise RuntimeError('Fixture must use only its isolated internal network')
        parent = json.loads(call([DOCKER, 'network', 'inspect', network]))[0]
        parent_labels = parent['Labels'] or {}
        if (not parent['Internal'] or parent_labels.get('com.gying.fixture') != KIND
                or parent_labels.get('com.gying.fixture.run') != run_id):
            raise RuntimeError('Fixture network owner or external isolation differs')
    for mount in facts['Mounts']:
        if mount['Type'] == 'volume':
            volume = json.loads(call([DOCKER, 'volume', 'inspect', mount['Name']]))[0]
            labels = volume['Labels'] or {}
            if labels.get('com.gying.fixture') != KIND or labels.get('com.gying.fixture.run') != run_id:
                raise RuntimeError('Unexpected persistent or anonymous volume in a fixture')
    return facts


def state_snapshot(identifier, run_id):
    owned(identifier, run_id)
    data = call([DOCKER, 'exec', identifier, 'sh', '-ec',
                 "test -f /app/data/ai-state/queue.bin; test -f /run/gying-ai/queue.key; "
                 "! grep -a -q 'heap-fixture-answer' /app/data/ai-state/queue.bin; "
                 "wc -c < /app/data/ai-state/queue.bin; sha256sum /run/gying-ai/queue.key /app/data/ai-state/queue.bin"]).decode().splitlines()
    size = int(data[0].strip())
    if not 1 <= size <= 4 * 1024 ** 2:
        raise RuntimeError('Synthetic encrypted state exceeds its budget')
    return {'bytes': size, 'keySha256': data[1].split()[0], 'stateSha256': data[2].split()[0], 'plaintextAnswerAbsent': True}


def worker_counters(identifier, run_id):
    facts = owned(identifier, run_id)
    if not facts['State']['Running']:
        return {'running': False, 'exit': facts['State']['ExitCode'], 'oomKilled': facts['State']['OOMKilled']}
    raw = call([DOCKER, 'exec', identifier, 'sh', '-ec',
                "cat /sys/fs/cgroup/memory.events; printf '\nPEAK\n'; cat /sys/fs/cgroup/memory.peak /sys/fs/cgroup/memory.current /sys/fs/cgroup/cpu.stat"]).decode()
    events, sizes = raw.split('\nPEAK\n', 1)
    peak, current, *cpu = sizes.splitlines()
    return {'running': True, 'memoryEvents': {key: int(value) for key, value in (line.split() for line in events.splitlines())},
            'peakBytes': int(peak), 'currentBytes': int(current), 'cpuUsec': int(dict(line.split() for line in cpu)['usage_usec'])}


def mysql_counters(identifier, run_id):
    result = worker_counters(identifier, run_id)
    if not result['running'] or result['memoryEvents']['oom'] or result['memoryEvents']['oom_kill']:
        raise RuntimeError('MySQL fixture stopped or exceeded its memory budget')
    return result


def mysql_statement_counters(identifier, run_id, database):
    owned(identifier, run_id)
    if not re.fullmatch(r'heap_fixture_[a-f0-9]{12}', database):
        raise ValueError('Unexpected isolated database name')
    statement = ("SELECT COALESCE(SUM(COUNT_STAR),0), COALESCE(SUM(SUM_TIMER_WAIT),0), "
                 "COALESCE(SUM(SUM_ROWS_EXAMINED),0), COALESCE(SUM(SUM_ROWS_SENT),0), COUNT(*) "
                 "FROM performance_schema.events_statements_summary_by_digest "
                 "WHERE SCHEMA_NAME='" + database + "' AND DIGEST IS NOT NULL")
    output = call([DOCKER, 'exec', identifier, 'mysql', '-h127.0.0.1', '-uroot', '--batch',
                   '--skip-column-names', '--raw', '-e', statement]).decode().strip()
    fields = output.split('\t')
    if len(fields) != 5 or any(not value.isdecimal() for value in fields):
        raise RuntimeError('MySQL statement summary is unavailable or malformed')
    names = ('statementCount', 'statementTimerPicoseconds', 'rowsExamined', 'rowsSent', 'digestCount')
    return dict(zip(names, map(int, fields)))


def counter_delta(before, after):
    if before.keys() != after.keys():
        raise ValueError('Counter fields changed during the workload')
    values = {key: after[key] - before[key] for key in before}
    if any(value < 0 for value in values.values()):
        raise ValueError('A fixture counter reset during the workload')
    return values


def snapshot(identifier, run_id, clock_ticks=None):
    owned(identifier, run_id)
    raw = call([DOCKER, 'exec', identifier, 'cat', '/tmp/hsperfdata_gying/1'])
    memory = memory_summary(parse_perf(raw))
    text = call([DOCKER, 'exec', identifier, 'sh', '-ec',
                 "cat /sys/fs/cgroup/cpu.stat; printf '\nMEMORY\n'; cat /sys/fs/cgroup/memory.current /sys/fs/cgroup/memory.peak; printf '\nEVENTS\n'; cat /sys/fs/cgroup/memory.events; printf '\nMEMSTAT\n'; cat /sys/fs/cgroup/memory.stat; printf '\nRSS\n'; cat /proc/1/status" ]).decode()
    cpu, rest = text.split('\nMEMORY\n', 1)
    sizes, rest = rest.split('\nEVENTS\n', 1)
    events, rest = rest.split('\nMEMSTAT\n', 1)
    raw_stats, status = rest.split('\nRSS\n', 1)
    memory_stats = {key: int(value) for key, value in (line.split() for line in raw_stats.splitlines())}
    memory.update({'cgroupCpuUsec': int(dict(line.split() for line in cpu.splitlines())['usage_usec']),
                   'cgroupMemoryBytes': int(sizes.splitlines()[0]), 'cgroupPeakBytes': int(sizes.splitlines()[1]),
                   'memoryEvents': {key: int(value) for key, value in (line.split() for line in events.splitlines())},
                   'memoryStatBytes': {key: memory_stats[key] for key in ('anon', 'file', 'kernel', 'shmem', 'file_mapped') if key in memory_stats},
                   'processRssKiB': {key: int(value) for key, value in re.findall(r'^(RssAnon|RssFile|RssShmem):\s+(\d+)', status, re.M)},
                   'rssKiB': int(re.search(r'^VmRSS:\s+(\d+)', status, re.M).group(1))})
    if clock_ticks is not None:
        memory['processCpu'] = parse_process_cpu(call([DOCKER, 'exec', identifier, 'sh', '-c', READ_PROCESS_CPU]).decode())
        memory['clockTicksPerSecond'] = clock_ticks
    return memory


def cleanup(identifier, run_id):
    facts = owned(identifier, run_id)
    if facts['State']['Running']:
        call([DOCKER, 'stop', '--time', '20', identifier], timeout=40)
    call([DOCKER, 'rm', identifier])


def comparison_matrix(smoke, cpu_diagnostic, capacity_baseline=False, research_rate_diagnostic=False, research_samples=250):
    if sum((smoke, cpu_diagnostic, capacity_baseline, research_rate_diagnostic)) > 1:
        raise ValueError('Smoke, CPU, capacity and Research rate diagnostics are separate protocols')
    if capacity_baseline:
        return 1000, 3, 0
    if research_rate_diagnostic:
        return research_samples, 3, 0
    if cpu_diagnostic:
        return 1000, 1, 3
    return (10, 1, 1) if smoke else (1000, 3, 3)


def compare(results, samples, repeats, application_work=False, recommendation_work=False):
    if repeats not in (1, 3) or samples not in (10, 1000) or len(results) != 2 * repeats:
        raise ValueError('Only the complete bounded comparison matrices are permitted')
    if len({(row['round'], row['mode']) for row in results}) != len(results):
        raise ValueError('Duplicate comparison arms cannot be hidden')
    pairs = []
    for iteration in range(1, repeats + 1):
        pair = {row['mode']: row for row in results if row['round'] == iteration}
        if set(pair) != {'baseline', 'candidate'}:
            raise ValueError('A complete paired backend comparison is required')
        old, new = pair['baseline'], pair['candidate']
        expected = list(WORKER.RECOMMENDATION_KINDS if recommendation_work else WORKER.APPLICATION_KINDS if application_work else WORKER.KINDS)
        if (not old['complete'] or not new['complete'] or expected != new['expectedCases']
                or len(old['loads']) != len(expected) or len(new['loads']) != len(expected)
                or [row['case'] for row in old['loads']] != expected or [row['case'] for row in new['loads']] != expected):
            raise ValueError('A complete declared workload matrix is required')
        cases = []
        for before, after in zip(old['loads'], new['loads']):
            if before['case'] != after['case'] or before['samples'] != samples or after['samples'] != samples:
                raise ValueError('Workloads are not comparable')
            if any(not isinstance(row.get(key), (int, float)) or not math.isfinite(row[key]) or row[key] <= 0
                   for row in (before, after) for key in ('p95Ms', 'backendCpuUsec')):
                raise ValueError('Finite positive latency and CPU observations are required')
            if any(row.get('failures') != 0 or row.get('successful') != samples for row in (before, after)):
                raise ValueError('Successful work counts cannot be omitted')
            limit = max(2, before['p95Ms'] * .05)
            cases.append({'case': before['case'], 'digestEqual': before['digest'] == after['digest'],
                          'p95RegressionMs': after['p95Ms'] - before['p95Ms'], 'allowedRegressionMs': limit,
                          'p95Passed': after['p95Ms'] <= before['p95Ms'] + limit,
                          'cpuRatio': after['backendCpuUsec'] / before['backendCpuUsec']})
        pairs.append({'round': iteration, 'cases': cases,
                      'idleMemoryRatio': new['idle'][-1]['cgroupMemoryBytes'] / old['idle'][-1]['cgroupMemoryBytes'],
                      'idleRssRatio': new['idle'][-1]['rssKiB'] / old['idle'][-1]['rssKiB'],
                      'peakMemoryRatio': new['afterLoad']['cgroupPeakBytes'] / old['afterLoad']['cgroupPeakBytes']})
    complete_samples = repeats == 3 and samples == 1000
    correctness = all(case['digestEqual'] for pair in pairs for case in pair['cases'])
    performance = all(case['p95Passed'] and case['cpuRatio'] <= 1.05 for pair in pairs for case in pair['cases'])
    idle_limit = 1.05 if application_work else .8
    resource = all(pair['idleMemoryRatio'] <= idle_limit and pair['idleRssRatio'] <= idle_limit and pair['peakMemoryRatio'] <= 1.05 for pair in pairs)
    return {'pairs': pairs, 'correctnessPassed': correctness, 'sufficientSamples': complete_samples,
            'performancePassed': performance, 'resourcePassed': resource,
            'comparisonKind': 'recommendation-work' if recommendation_work else 'research-work' if application_work else 'heap-policy',
            'fullFixtureGatePassed': complete_samples and correctness and performance and resource,
            'productionReady': False}


def current_runtime_options(env, production_memory):
    options = env.get('JAVA_OPTS', '').split()
    fixed_system_options = {'-Duser.timezone=Asia/Shanghai'}
    allowed_netty_option = re.compile(r'-Dio[.]netty[.]allocator[.](?:numDirectArenas|numHeapArenas|maxOrder)=[0-9]+')
    if not options or any(not JVM_FLAG.fullmatch(option) and option not in fixed_system_options
                          and not allowed_netty_option.fullmatch(option) for option in options):
        raise ValueError('Current backend JVM options include an unreviewed argument')
    reported = [option for option in options if JVM_FLAG.fullmatch(option)]
    if reported != production_memory['memoryFlags']:
        raise ValueError('Current JVM memory flags differ from the backend environment')
    return options


def capacity_baseline(results, samples, repeats, target_rps, maximum_rps):
    if (repeats != 3 or samples != 1000 or len(results) != repeats
            or not math.isfinite(target_rps) or target_rps <= 0 or target_rps != maximum_rps):
        raise ValueError('Capacity baseline requires three complete current-version runs')
    cases = tuple(WORKER.KINDS)
    concurrency_levels = (1, 2, 4)
    expected = {(case, concurrency) for case in cases for concurrency in concurrency_levels}
    validated = []
    for round_number, row in enumerate(results, 1):
        if row.get('mode') != 'baseline' or row.get('round') != round_number or row.get('complete') is not True:
            raise ValueError('Capacity rows must be complete and in run order')
        observed = set()
        for result in row.get('loads', []):
            key = (result.get('case'), result.get('concurrency'))
            if key not in expected or key in observed:
                raise ValueError('Unexpected or duplicate capacity workload')
            observed.add(key)
            if (result.get('samples') != samples or result.get('successful') != samples
                    or result.get('failures') != 0 or result.get('scheduledRps') != target_rps
                    or result.get('pacedRps') != target_rps
                    or not math.isfinite(result.get('achievedRps', float('nan'))) or result['achievedRps'] <= 0
                    or not math.isfinite(result.get('dispatchDelayP95Ms', float('nan')))
                    or result['dispatchDelayP95Ms'] < 0
                    or any(type(result.get(metric)) not in (int, float) or not math.isfinite(result[metric]) or result[metric] <= 0
                           for metric in ('p95Ms', 'p99Ms', 'backendCpuUsec'))):
                raise ValueError('Capacity workload is incomplete or lacks queue measurements')
        if observed != expected:
            raise ValueError('Capacity run omitted one or more workload/concurrency pairs')
        validated.append({'round': round_number, 'workloads': len(observed)})
    return {'protocol': 'current-version-open-loop-policy-bound', 'runs': validated,
            'cases': list(cases), 'concurrencyLevels': list(concurrency_levels),
            'samplesPerCaseAndConcurrency': samples, 'scheduledRps': target_rps,
            'maximumAllowedRps': maximum_rps, 'entryPolicyBound': target_rps >= maximum_rps,
            'requestBudgetPassed': True, 'latencySloPassed': None,
            'capacityUpperBoundEstablished': False,
            'interpretation': 'Per-route lower-bound measurements under the fixture rate cap; no mixed-traffic profile or product latency SLO was supplied.',
            'productionReady': False}


def research_flight_summary(row, recording, reducer):
    if row['mode'] != 'baseline' or not row['complete'] or len(row['loads']) != 1:
        raise ValueError('JFR requires one complete current-version load')
    load = row['loads'][0]
    if (load['case'] != 'research' or load['concurrency'] != 1 or load['scheduledRps'] != 4
            or load['samples'] != 320 or load['successful'] != 320 or load['failures'] != 0
            or load['windowEndEpochNs'] - load['windowStartEpochNs'] < 75_000_000_000
            or not 0 < recording.stat().st_size <= 48 * 1024 ** 2):
        raise ValueError('Incomplete Research JFR load or unbounded recording')
    raw = call(['java', '-Xmx192m', str(reducer), str(recording),
                str(load['windowStartEpochNs']), str(load['windowEndEpochNs'])])
    metrics = {}
    for line in raw.decode().splitlines():
        metric, key, value = line.split('\t')
        metrics.setdefault(metric, {})[key] = int(value)
    if any(metrics.get(metric, {}).get('http', 0) <= 0
           for metric in ('allocationSamples', 'allocationWeight.role', 'executionSamples.role')):
        raise ValueError('Missing HTTP samples in JFR window')
    return {'protocol': 'research-jfr', 'productionReady': False, 'metrics': metrics,
            'recordingSha256': hashlib.sha256(recording.read_bytes()).hexdigest(),
            'interpretation': 'Allocation weights are estimates. Top 20 per group. Execution samples are not CPU durations.'}


def research_rate_diagnostic(results, samples, repeats, rates):
    concurrency_levels = (1, 2, 4)
    expected = {(concurrency, rate) for concurrency in concurrency_levels for rate in rates}
    if repeats != 3 or not 10 <= samples <= 250 or len(results) != repeats or not expected:
        raise ValueError('Research rate diagnosis requires three complete runs')
    summaries = {}
    validated = []
    measures = {}
    for round_number, row in enumerate(results, 1):
        if row.get('mode') != 'baseline' or row.get('round') != round_number or row.get('complete') is not True:
            raise ValueError('Research rate rows must be complete and in run order')
        observed = set()
        for result in row.get('loads', []):
            key = (result.get('concurrency'), result.get('scheduledRps'))
            if result.get('case') != 'research' or key not in expected or key in observed:
                raise ValueError('Unexpected or duplicate Research workload')
            observed.add(key)
            sql = result.get('sqlStatementDelta')
            attribution = result.get('cpuAttribution')
            if not isinstance(sql, dict) or not isinstance(attribution, dict):
                raise ValueError('Research workload is missing SQL or JVM counters')
            achieved = result.get('achievedRps')
            dispatch_delay = result.get('dispatchDelayP95Ms')
            process_cpu = attribution.get('processCpuSeconds')
            if (result.get('samples') != samples or result.get('successful') != samples
                    or result.get('failures') != 0 or result.get('pacedRps') != result.get('scheduledRps')
                    or type(achieved) not in (int, float) or not math.isfinite(achieved) or achieved <= 0
                    or type(dispatch_delay) not in (int, float) or not math.isfinite(dispatch_delay) or dispatch_delay < 0
                    or any(type(result.get(metric)) not in (int, float) or not math.isfinite(result[metric]) or result[metric] <= 0
                           for metric in ('p95Ms', 'p99Ms', 'backendCpuUsec'))
                    or type(result.get('mysqlCpuUsec')) is not int or result['mysqlCpuUsec'] < 0
                    or any(type(sql.get(metric)) is not int or sql[metric] < 0
                           for metric in ('statementCount', 'statementTimerPicoseconds', 'rowsExamined', 'rowsSent', 'digestCount'))
                    or type(process_cpu) not in (int, float) or not math.isfinite(process_cpu) or process_cpu <= 0):
                raise ValueError('Research workload is incomplete or lacks CPU/SQL measurements')
            digest = result.get('digest')
            if not isinstance(digest, str) or not re.fullmatch(r'[0-9a-f]{64}', digest):
                raise ValueError('Research response digest is absent')
            summaries.setdefault(key, set()).add(digest)
            measures.setdefault(key, []).append({
                'achievedRps': achieved,
                'dispatchDelayP95Ms': dispatch_delay,
                'httpP95Ms': result['p95Ms'],
                'backendCpuMsPerRequest': result['backendCpuUsec'] / samples / 1000,
                'mysqlCpuMsPerRequest': result['mysqlCpuUsec'] / samples / 1000,
                'sqlStatementsPerRequest': sql['statementCount'] / samples,
                'sqlTimerMsPerRequest': sql['statementTimerPicoseconds'] / samples / 1_000_000_000,
            })
        if observed != expected:
            raise ValueError('Research run omitted one or more rate/concurrency pairs')
        validated.append({'round': round_number, 'workloads': len(observed)})
    if any(len(digests) != 1 for digests in summaries.values()):
        raise ValueError('Research response digest changed across repeated runs')
    grouped = []
    for concurrency in concurrency_levels:
        for rate in rates:
            rows = measures[(concurrency, rate)]
            grouped.append({'concurrency': concurrency, 'scheduledRps': rate, 'rounds': len(rows),
                            **{metric + 'Median': statistics.median(row[metric] for row in rows)
                               for metric in rows[0]}})
    return {'protocol': 'research-open-loop-rate-and-cpu-diagnostic', 'runs': validated,
            'case': 'research', 'concurrencyLevels': list(concurrency_levels), 'scheduledRatesRps': list(rates),
            'samplesPerRateAndConcurrency': samples, 'responseDigestsStable': True,
            'medianByRateAndConcurrency': grouped,
            'sqlStatementTimersAreWallTime': True,
            'interpretation': 'SQL statement timers, MySQL cgroup CPU, JVM thread CPU and HTTP latency are reported as separate counters. They are not subtracted from one another or treated as per-request phase durations.',
            'productionReady': False}


def main():
    global DOCKER
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--catalog', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--docker', default='docker', help='Docker CLI executable path, defaulting to PATH')
    protocol = parser.add_mutually_exclusive_group()
    protocol.add_argument('--smoke', action='store_true')
    protocol.add_argument('--cpu-diagnostic', action='store_true', help='One 1,000-sample Research AB pair with process/thread CPU clocks; never a complete admission matrix')
    protocol.add_argument('--capacity-baseline', action='store_true', help='Three current-version runs at the fixture request-rate cap, with open-loop arrivals and concurrency 1/2/4')
    protocol.add_argument('--research-rate-diagnostic', action='store_true', help='Three current-version Research runs at capped open-loop rates with SQL and JVM CPU counters')
    protocol.add_argument('--research-jfr', action='store_true', help='One bounded 80s Research flight recording on the current fixture image')
    parser.add_argument('--rate-samples', type=int, default=250, help='Samples per Research rate/concurrency pair, from 10 to 250')
    parser.add_argument('--candidate-jar', type=Path)
    parser.add_argument('--screen-evidence', type=Path)
    parser.add_argument('--compact-gate', type=Path)
    parser.add_argument('--application', choices=('research', 'recommendation', 'research-compact', 'home'), default='research')
    args = parser.parse_args()
    if args.capacity_baseline and (args.candidate_jar or args.screen_evidence or args.compact_gate or args.application != 'research'):
        parser.error('Capacity baseline uses only the current backend image and full declared fixture workload')
    research_diagnostic = args.research_rate_diagnostic or args.research_jfr
    if research_diagnostic and (args.candidate_jar or args.screen_evidence or args.compact_gate or args.application != 'research'):
        parser.error('Research diagnosis uses only the current backend image and Research route')
    if args.research_rate_diagnostic and not 10 <= args.rate_samples <= 250:
        parser.error('Research rate diagnostics require between 10 and 250 samples')
    if not args.research_rate_diagnostic and args.rate_samples != 250:
        parser.error('--rate-samples applies only to Research rate diagnostics')
    docker_path = Path(args.docker)
    if docker_path.is_file():
        DOCKER = str(docker_path.resolve())
    elif shutil.which(args.docker):
        DOCKER = args.docker
    else:
        parser.error('Docker CLI executable is unavailable')
    if args.application == 'research-compact' and (not args.candidate_jar or not args.screen_evidence or not args.compact_gate or args.cpu_diagnostic):
        parser.error('Compact Research needs its own screened artifact, predeclared gate and smoke/full protocol')
    if args.compact_gate and args.application != 'research-compact':
        parser.error('The compact gate is exclusive to compact Research')
    if args.application == 'recommendation' and (not args.candidate_jar or args.cpu_diagnostic):
        parser.error('Recommendation mode requires a screened recommendation JAR and its own full HTTP matrix')
    if args.application == 'home' and (not args.candidate_jar or not args.screen_evidence or args.cpu_diagnostic):
        parser.error('Homepage mode requires its screened mapper JAR and the full HTTP workload matrix')
    if args.cpu_diagnostic and not args.candidate_jar:
        parser.error('CPU diagnosis requires the same screened Research artifact, not a GC-policy change')
    repo = Path(__file__).resolve().parents[2]
    observed_repo = Path(call(['git', '-c', 'safe.directory=' + str(repo), 'rev-parse', '--show-toplevel']).decode().strip()).resolve()
    if observed_repo != repo:
        raise RuntimeError('The benchmark must run from its source repository')
    output = args.output.resolve()
    catalog = args.catalog.resolve(strict=True)
    if output.exists() or output.is_relative_to(repo) or catalog.stat().st_size > 128 * 1024 ** 2:
        raise ValueError('Use a new evidence directory outside the repository and the bounded frozen catalog')
    catalog_sha = hashlib.sha256(catalog.read_bytes()).hexdigest()
    if catalog_sha != '83a1356d077370ed2f00487c21f3d5fd8478ecdadd717873232b7fb56f6be129':
        raise ValueError('The frozen complete catalog fingerprint differs')
    backend, source = inspect(BACKEND), inspect(SOURCE)
    original = identity(backend)
    if backend['Config']['User'] != 'gying' or not backend['State']['Running'] or not source['State']['Running']:
        raise RuntimeError('Expected production identity is not running')
    production_memory = memory_summary(parse_perf(call([DOCKER, 'exec', backend['Id'], 'cat', '/tmp/hsperfdata_gying/1'])))
    env = dict(item.split('=', 1) for item in backend['Config']['Env'])
    current_version_diagnostic = args.capacity_baseline or research_diagnostic
    runtime_options = current_runtime_options(env, production_memory) if current_version_diagnostic else None
    if not current_version_diagnostic and set(production_memory['memoryFlags']) != set(policy_options('baseline', 'free-ratio', 60000)):
        raise RuntimeError('The baseline policy no longer matches the reviewed production memory flags')
    images = {'backend': backend['Image'], 'worker': source['Image'], 'minio': inspect(MINIO)['Image']}
    for role, tag in (('mysql', 'mysql:8.0'), ('redis', 'redis:7-alpine')):
        images[role] = call([DOCKER, 'image', 'inspect', tag, '--format', '{{.Id}}']).decode().strip()
    maximum_rps = min(16, int(env.get('API_GLOBAL_RATE_LIMIT_PER_MINUTE', '1200')) / 75)
    if maximum_rps < 1:
        raise ValueError('The observed API global request budget is below the fixture minimum')
    if args.research_jfr and maximum_rps < 4:
        raise ValueError('Research JFR requires an allowed rate of 4 RPS')
    target_rps = maximum_rps
    research_rates = tuple(sorted({min(float(rate), maximum_rps) for rate in (2, 4, 6, 8)}))
    overlay = screen = None
    candidate_jar = args.candidate_jar.resolve(strict=True) if args.candidate_jar else None
    if bool(args.screen_evidence) != bool(candidate_jar):
        parser.error('Research mode requires both candidate JAR and passed screen evidence')
    output.mkdir(parents=True)
    if candidate_jar:
        source_jar = output / 'production.jar'
        call([DOCKER, 'cp', backend['Id'] + ':' + JAR, str(source_jar)])
        if args.application == 'research-compact':
            from catalog_compact_artifact import load_screen, verify_overlay
            screen = load_screen(args.screen_evidence, args.compact_gate)
            overlay = verify_overlay(source_jar, candidate_jar)
        else:
            from research_runtime_patch import verify_overlay
            overlay = verify_overlay(source_jar, candidate_jar, scope=args.application)
            if args.application == 'home':
                from home_sql_work_profile import load_screen
                screen = load_screen(args.screen_evidence, source_jar, candidate_jar, catalog_sha, images)
            else:
                screen = json.loads(args.screen_evidence.read_text(encoding='utf-8'))
        if not screen.get('complete') or screen.get('productionChanged') is not False or not screen.get('acceptance', {}).get('screenPassed'):
            raise ValueError('Application screen has not passed')
        if screen['candidateClasses'] != overlay['candidateClasses'] or screen['runtimeJarSha256'] != overlay['sourceJarSha256']:
            raise ValueError('HTTP candidate differs from the screened application')
        frozen_jar = output / 'candidate.jar'
        shutil.copyfile(candidate_jar, frozen_jar)
        if hashlib.sha256(frozen_jar.read_bytes()).hexdigest() != overlay['candidateJarSha256']:
            raise ValueError('Candidate JAR changed while freezing it')
        candidate_jar = frozen_jar
    schema_raw = call([DOCKER, 'exec', source['Id'], 'python', '-c', SCHEMA_QUERY])
    if len(schema_raw) > 2 * 1024 ** 2:
        raise ValueError('Observed schema exceeds its evidence budget')
    schema = json.loads(schema_raw)
    (output / 'schema.json').write_bytes(schema_raw)
    worker_path = repo / 'tools/benchmarks/full_backend_heap_worker.py'
    shutil.copyfile(worker_path, output / 'worker.py')
    scripts = [Path(__file__).resolve(), worker_path, repo / 'tools/maintenance/heap_policy_compare.py', repo / 'tools/maintenance/jvm_memory_sample.py']
    if candidate_jar:
        if args.application == 'research-compact':
            scripts += [repo / 'tools/maintenance/catalog_compact_artifact.py', repo / 'tools/maintenance/catalog_tokenizer_artifact.py',
                        repo / 'tools/maintenance/catalog_loaded_profile.py']
        else:
            scripts += [repo / 'tools/maintenance/research_runtime_patch.py', repo / 'tools/maintenance/research_work_profile.py']
            scripts.append(repo / 'tools/maintenance/work_profile_matrix.py')
        if args.application == 'recommendation':
            scripts.append(repo / 'tools/maintenance/recommendation_work_profile.py')
        if args.application == 'home':
            scripts.append(repo / 'tools/maintenance/home_sql_work_profile.py')
    scripts.append(repo / 'tools/maintenance/jvm_cpu_accounting.py')
    flight_options = []
    if args.research_jfr:
        reducer = repo / 'tools/benchmarks/ResearchFlightSummary.java'
        scripts.append(reducer)
        flight_options = ['-XX:StartFlightRecording=filename=/results/active.jfr,settings=profile,maxsize=32m,dumponexit=true']
    fingerprints = {str(path.relative_to(repo)): hashlib.sha256(path.read_bytes()).hexdigest() for path in scripts}
    for script in scripts:
        shutil.copyfile(script, output / ('source-' + script.name))
    report = {'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'sourceCommit': call(['git', '-c', 'safe.directory=' + str(repo), 'rev-parse', 'HEAD']).decode().strip(),
              'productionIdentity': original, 'productionMemoryFlags': production_memory['memoryFlags'], 'images': images, 'schemaVersion': schema['version'],
              'triggerGrantObserved': schema['triggerGrantObserved'], 'sourceFingerprints': fingerprints,
              'comparisonKind': ('capacity-baseline' if args.capacity_baseline else 'research-jfr' if args.research_jfr
                                 else 'research-rate-diagnostic' if args.research_rate_diagnostic
                                 else args.application + '-work' if candidate_jar else 'heap-policy'),
              'applicationOverlay': overlay,
              'catalogSha256': catalog_sha, 'schemaSha256': hashlib.sha256(schema_raw).hexdigest(),
              'periodicIntervalMs': 60000, 'caseBudgetSeconds': 600, 'complete': False, 'productionChanged': False, 'productionReady': False,
              'smokeOnly': args.smoke, 'diagnosticOnly': args.cpu_diagnostic or research_diagnostic,
              'capacityBaseline': args.capacity_baseline, 'researchRateDiagnostic': args.research_rate_diagnostic,
              'results': [], 'actions': [], 'cleanup': [],
              'limits': {'backendCpu': 4, 'backendMemoryBytes': original['memory'], 'workerMemoryBytes': 128 * 1024 ** 2,
                         'mysqlMemoryBytes': 768 * 1024 ** 2, 'mysqlDataAndSortBytes': 512 * 1024 ** 2},
              'limitations': ['Existing Spring backend image with observed table definitions, public catalog and synthetic resource links/users',
                              'Isolated Linux MySQL image is not the Windows production engine; version is recorded separately',
                              'External accounts, LLM/embedding runtimes, crawler/publisher work and private histories are not replayed',
                              'HTTP work is paced below existing security quotas; achieved RPS is not unthrottled capacity',
                              'Only fixture gates are evaluated; real entry-point, write-cycle, rollout and long-term gates remain separate']}
    if args.capacity_baseline:
        report['capacityProfile'] = {'scheduledRps': target_rps, 'maximumAllowedRps': maximum_rps,
                                     'concurrencyOrder': [[1, 2, 4], [2, 4, 1], [4, 1, 2]],
                                     'arrivalModel': 'absolute scheduled arrival times; executor delay recorded before HTTP dispatch',
                                     'runtimeOptionCount': len(runtime_options),
                                     'runtimeOptionsSha256': hashlib.sha256(' '.join(runtime_options).encode()).hexdigest(),
                                     'mixedTraffic': False,
                                     'limitations': ['Synthetic fixture requests do not call external models, crawlers or publishers',
                                                     'No current production latency SLO or mixed endpoint distribution was provided']}
    if args.research_rate_diagnostic:
        report['researchRateProfile'] = {'scheduledRatesRps': list(research_rates),
                                         'maximumAllowedRps': maximum_rps,
                                         'concurrencyOrder': [[1, 2, 4], [2, 4, 1], [4, 1, 2]],
                                         'samplesPerRateAndConcurrency': args.rate_samples,
                                         'runtimeOptionCount': len(runtime_options),
                                         'runtimeOptionsSha256': hashlib.sha256(' '.join(runtime_options).encode()).hexdigest(),
                                         'statementSummary': 'MySQL digest totals filtered to the isolated fixture database; SQL text is not recorded',
                                         'limitations': ['MySQL statement timers are elapsed time, not CPU time',
                                                         'JVM thread roles are aggregate counters and do not provide per-request spans',
                                                         'Warm Research requests use the shared in-memory catalog; occasional SQL may include asynchronous TTL refresh work',
                                                         'Counter probes and the isolated Linux MySQL engine add measurement overhead']}
    if args.application == 'home':
        from home_sql_work_profile import check_http, recent_digest
        report['homeSqlScreen'] = screen
        report['expectedRecentDigest'] = recent_digest(WORKER.catalog_rows(catalog))
    if not schema['triggerGrantObserved']:
        report['limitations'].append('Source DB identity has no observed trigger visibility grant; an empty trigger list does not prove absence of production triggers')
    if args.cpu_diagnostic:
        report['limitations'] += ['One fixed AB pair only; CPU attribution is not a rerun or reversal of the rejected three-pair admission matrix',
                                  'Matching-thread CPU clocks omit exited/new threads and have non-atomic read differences; these are reported, never subtracted from cgroup CPU',
                                  'Production JVM parameters, the original CPU/memory budgets, warmup and workload order remain unchanged']
    samples, repeats, idle_periods = comparison_matrix(args.smoke, args.cpu_diagnostic, args.capacity_baseline,
                                                       args.research_rate_diagnostic, args.rate_samples)
    if args.research_jfr:
        samples, repeats, idle_periods = 320, 1, 0
        report['flightOptions'] = flight_options
    try:
        for iteration in range(1, repeats + 1):
            modes = ('baseline',) if current_version_diagnostic else (('baseline', 'candidate') if iteration % 2 else ('candidate', 'baseline'))
            for mode in modes:
                run_id = uuid.uuid4().hex[:12]
                arm = output / (mode + '-' + str(iteration))
                arm.mkdir()
                value = {'runId': run_id, 'database': 'heap_fixture_' + run_id, 'apiHost': 'heap-backend-' + run_id, 'dbPassword': secrets.token_hex(32),
                         'minioIdentity': 'heap-fixture',
                         'redisSecret': secrets.token_hex(32), 'jwtSecret': secrets.token_hex(32), 'bridgeSecret': secrets.token_hex(32),
                         'minioSecret': secrets.token_hex(32), 'internalSecret': secrets.token_hex(32),
                         'jwtIssuedAt': int(time.time()), 'globalRate': int(env.get('API_GLOBAL_RATE_LIMIT_PER_MINUTE', '1200'))}
                (arm / 'context.json').write_text(json.dumps(value), encoding='utf-8')
                variables = {'SPRING_PROFILES_ACTIVE': 'prod', 'SPRING_SQL_INIT_MODE': 'never', 'SERVER_PORT': '8080', 'DB_HOST': 'heap-mysql-' + run_id, 'DB_PORT': '3306', 'DB_NAME': value['database'], 'DB_USER': 'heap_app', 'DB_PASSWORD': value['dbPassword'],
                             'REDIS_HOST': 'heap-redis-' + run_id, 'REDIS_PORT': '6379', 'REDIS_PASSWORD': value['redisSecret'],
                             'JWT_SECRET': value['jwtSecret'], 'APP_AI_BRIDGE_TOKEN': value['bridgeSecret'], 'APP_INTERNAL_TOKEN': value['internalSecret'],
                             'GYING_SOURCE_API_TOKEN': value['internalSecret'], 'SOCIAL_PUBLISHER_TOKEN': value['internalSecret'],
                             'CORS_ALLOWED_ORIGIN': 'https://fixture.invalid', 'APP_PUBLIC_BASE_URL': 'https://fixture.invalid',
                             'MINIO_ENDPOINT': 'http://heap-minio-' + run_id + ':9000', 'MINIO_ACCESS_KEY': value['minioIdentity'], 'MINIO_SECRET_KEY': value['minioSecret'],
                             'MINIO_BUCKET': 'heap-posters', 'MINIO_URL_PREFIX': '/media/', 'MINIO_SECURE': 'false',
                             'APP_TRUSTED_PROXIES': '127.0.0.1', 'APP_AI_STATE_FILE': '/app/data/ai-state/queue.bin', 'APP_AI_STATE_KEY_FILE': '/run/gying-ai/queue.key',
                             'RESOURCE_HUB_ENABLED': 'false', 'RESOURCE_HUB_WORKER_ENABLED': 'false', 'RESOURCE_HUB_TMDB_AUTO_SYNC_ENABLED': 'false',
                             'RESOURCE_HUB_GYING_AUTO_SYNC_ENABLED': 'false', 'RESOURCE_HUB_DISCOVERED_RETRY_ENABLED': 'false', 'QQ_BOT_ENABLED': 'false',
                             'XUNLEI_ENABLED': 'false', 'XUNLEI_SHARE_ENABLED': 'false', 'QUARK_DIRECTORY_AI_ENABLED': 'false',
                             'GYING_SOURCE_BASE_URL': 'http://127.0.0.1:1', 'SOCIAL_PUBLISHER_BASE_URL': 'http://127.0.0.1:1', 'TZ': 'Asia/Shanghai'}
                for key in ('API_RATE_LIMIT_PER_MINUTE', 'API_GLOBAL_RATE_LIMIT_PER_MINUTE'):
                    if key in env:
                        variables[key] = env[key]
                (arm / 'backend.env').write_text('\n'.join(key + '=' + val for key, val in variables.items()) + '\n', encoding='utf-8')
                common = ['--pull', 'never', '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
                          '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id]
                created = []
                volumes = []
                network = 'full-heap-net-' + run_id
                network_created = False
                try:
                    existing = subprocess.run([DOCKER, 'network', 'inspect', network], capture_output=True, timeout=15)
                    if existing.returncode == 0:
                        raise RuntimeError('Refusing to reuse an existing fixture network')
                    call([DOCKER, 'network', 'create', '--internal', '--label', 'com.gying.fixture=' + KIND,
                          '--label', 'com.gying.fixture.run=' + run_id, network])
                    network_created = True
                    for role in ('data', 'key'):
                        name = 'full-heap-' + role + '-' + run_id
                        exists = subprocess.run([DOCKER, 'volume', 'inspect', name], capture_output=True, timeout=15)
                        if exists.returncode == 0:
                            raise RuntimeError('Refusing to reuse an existing fixture volume')
                        call([DOCKER, 'volume', 'create', '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id, name])
                        volumes.append(name)
                    prepare = ("import os,sys; material=sys.stdin.buffer.read(65); "
                               "assert len(material)==32; os.makedirs('/data/ai-state',exist_ok=True); "
                               "open('/keys/queue.key','xb').write(material); os.chmod('/keys/queue.key',0o600); "
                               "os.chown('/keys/queue.key',10001,10001); "
                               "os.chmod('/data/ai-state',0o700); os.chown('/data/ai-state',10001,10001); "
                               "os.chmod('/data',0o700); os.chown('/data',10001,10001); "
                               "os.chmod('/keys',0o700); os.chown('/keys',10001,10001)")
                    helper = call([DOCKER, 'create', *common, '--network', 'none', '--user', '0:0', '--cap-add', 'CHOWN',
                                   '--memory', '64m', '--cpus', '.5', '--pids-limit', '32', '--interactive',
                                   '--mount', 'type=volume,source=' + volumes[0] + ',target=/data',
                                   '--mount', 'type=volume,source=' + volumes[1] + ',target=/keys', '--entrypoint', 'python', images['worker'], '-c', prepare]).decode().strip()
                    created.append(helper)
                    owned(helper, run_id)
                    call([DOCKER, 'start', '--attach', '--interactive', helper], data=secrets.token_bytes(32))
                    if owned(helper, run_id)['State']['ExitCode'] != 0:
                        raise RuntimeError('Private fixture volume preparation failed')
                    mysql = call([DOCKER, 'create', *common, '--network', network, '--hostname', 'heap-mysql-' + run_id, '--network-alias', 'heap-mysql-' + run_id,
                                  '--user', '999:999', '--memory', '768m', '--cpus', '1', '--pids-limit', '256',
                                  '--tmpfs', '/var/lib/mysql:rw,nosuid,size=512m,uid=999,gid=999', '--tmpfs', '/var/run/mysqld:rw,nosuid,size=16m,uid=999,gid=999',
                                  '--tmpfs', '/tmp:rw,nosuid,size=64m,mode=1777', '--env', 'MYSQL_ALLOW_EMPTY_PASSWORD=yes', '--env', 'MYSQL_ROOT_HOST=%', '--env', 'MYSQL_DATABASE=' + value['database'],
                                  '--env', 'MYSQL_INITDB_SKIP_TZINFO=1', '--env', 'TZ=Asia/Shanghai', images['mysql'], '--mysqlx=OFF', '--skip-log-bin', '--innodb-buffer-pool-size=64M', '--tmpdir=/var/lib/mysql',
                                  '--character-set-server=' + schema['charset'], '--collation-server=' + schema['collation'], '--sql-mode=' + schema['sqlMode']]).decode().strip()
                    created.append(mysql)
                    owned(mysql, run_id)
                    call([DOCKER, 'start', mysql])
                    for attempt in range(100):
                        ping = subprocess.run([DOCKER, 'exec', mysql, 'mysqladmin', '-h127.0.0.1', '-uroot', 'ping'], capture_output=True, timeout=10)
                        if not ping.returncode:
                            break
                        time.sleep(1)
                    else:
                        raise RuntimeError('Fixture MySQL did not initialize')
                    marker = "CREATE TABLE __gying_heap_fixture(run_id CHAR(12) PRIMARY KEY); INSERT INTO __gying_heap_fixture VALUES ('" + run_id + "');"
                    call([DOCKER, 'exec', '-i', mysql, 'mysql', '-h127.0.0.1', '-uroot', value['database']], data=marker.encode())
                    call([DOCKER, 'exec', '-i', mysql, 'mysql', '-h127.0.0.1', '-uroot'],
                         data=b"UPDATE performance_schema.setup_consumers SET ENABLED='YES' WHERE NAME IN ('events_statements_history_long','statements_digest');")
                    if research_diagnostic:
                        marker_probe = "SELECT run_id FROM __gying_heap_fixture WHERE run_id='" + run_id + "'"
                        marker_result = call([DOCKER, 'exec', mysql, 'mysql', '-h127.0.0.1', '-uroot', '--database',
                                              value['database'], '--batch', '--skip-column-names', '-e', marker_probe]).decode().strip()
                        marker_summary = mysql_statement_counters(mysql, run_id, value['database'])
                        if marker_result != run_id or marker_summary['statementCount'] < 1 or marker_summary['statementTimerPicoseconds'] <= 0:
                            raise RuntimeError('MySQL statement digest instrumentation did not capture its fixture marker')
                    grant = "CREATE USER 'heap_app'@'%' IDENTIFIED BY '" + value['dbPassword'] + "'; GRANT ALL ON `" + value['database'] + "`.* TO 'heap_app'@'%';"
                    call([DOCKER, 'exec', '-i', mysql, 'mysql', '-h127.0.0.1', '-uroot'], data=grant.encode())
                    for role, command, budget in (('redis', ['redis-server', '--save', '', '--appendonly', 'no', '--requirepass', value['redisSecret']], '64m'),
                                                  ('minio', ['server', '/data'], '256m')):
                        extra = ['--entrypoint', command[0]] if role == 'redis' else ['--env', f"MINIO_ROOT_USER={value['minioIdentity']}", '--env', f"MINIO_ROOT_PASSWORD={value['minioSecret']}"]
                        identifier = call([DOCKER, 'create', *common, '--network', network, '--hostname', 'heap-' + role + '-' + run_id, '--network-alias', 'heap-' + role + '-' + run_id,
                                           '--memory', budget, '--cpus', '1', '--pids-limit', '256',
                                           '--tmpfs', '/tmp:rw,nosuid,size=32m,mode=1777', '--tmpfs', '/data:rw,nosuid,size=32m,mode=1777',
                                           *extra, images[role], *(command[1:] if role == 'redis' else command)]).decode().strip()
                        created.append(identifier)
                        owned(identifier, run_id)
                        call([DOCKER, 'start', identifier])
                    worker = call([DOCKER, 'create', *common, '--network', network, '--user', '10001:10001', '--memory', '128m', '--cpus', '1', '--pids-limit', '128',
                                   '--tmpfs', '/tmp:rw,nosuid,size=16m,mode=1777', '--env', 'GYING_HEAP_FIXTURE=internal-network-mysql',
                                   '--mount', 'type=bind,source=' + str(output / 'worker.py') + ',target=/worker.py,readonly',
                                   '--mount', 'type=bind,source=' + str(output / 'schema.json') + ',target=/schema.json,readonly',
                                   '--mount', 'type=bind,source=' + str(catalog) + ',target=/catalog.json,readonly',
                                   '--mount', 'type=bind,source=' + str(arm / 'context.json') + ',target=/context.json,readonly',
                                   '--mount', 'type=bind,source=' + str(arm) + ',target=/results', '--entrypoint', 'python', images['worker'], '-c', 'import time; time.sleep(7200)']).decode().strip()
                    created.append(worker)
                    owned(worker, run_id)
                    call([DOCKER, 'start', worker])
                    variables['APP_TRUSTED_PROXIES'] = inspect(worker)['NetworkSettings']['Networks'][network]['IPAddress']
                    (arm / 'backend.env').write_text('\n'.join(key + '=' + val for key, val in variables.items()) + '\n', encoding='utf-8')
                    def action(name, filename, extra=(), timeout=150):
                        owned(worker, run_id)
                        started = time.monotonic()
                        counters_before = worker_counters(worker, run_id)
                        if not counters_before['running']:
                            raise RuntimeError('The fixture worker is not running')
                        process = subprocess.run([DOCKER, 'exec', worker, 'python', '/worker.py', '--context', '/context.json', '--catalog', '/catalog.json', '--schema', '/schema.json',
                                                  '--output', '/results/' + filename, '--action', name, *extra], capture_output=True, timeout=timeout)
                        (arm / (filename + '.worker.log')).write_bytes(process.stdout + process.stderr)
                        observation = {'mode': mode, 'round': iteration, 'action': name, 'output': filename, 'execExit': process.returncode,
                                       'elapsedSeconds': time.monotonic() - started, 'before': counters_before, 'after': worker_counters(worker, run_id)}
                        report['actions'].append(observation)
                        (output / 'summary.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
                        if process.returncode:
                            owned(mysql, run_id)
                            diagnostic = subprocess.run([DOCKER, 'exec', mysql, 'mysql', '-h127.0.0.1', '-uroot', '--batch', '--skip-column-names', '-e',
                                                         "SELECT MYSQL_ERRNO,MESSAGE_TEXT,SQL_TEXT FROM performance_schema.events_statements_history_long WHERE MYSQL_ERRNO>0 ORDER BY TIMER_END DESC LIMIT 5"], capture_output=True, timeout=20)
                            (arm / (filename + '.sql-errors.log')).write_bytes(diagnostic.stdout + diagnostic.stderr)
                            filesystem = subprocess.run([DOCKER, 'exec', mysql, 'df', '-B1', '/tmp', '/var/lib/mysql'], capture_output=True, timeout=15)
                            (arm / (filename + '.filesystem.log')).write_bytes(filesystem.stdout + filesystem.stderr)
                            raise RuntimeError('Fixture action failed: ' + name + '; see bounded local diagnostic logs')
                        if not observation['after']['running']:
                            raise RuntimeError('The fixture worker stopped during an action')
                        if observation['after']['memoryEvents']['oom_kill'] != observation['before']['memoryEvents']['oom_kill']:
                            raise RuntimeError('A worker subprocess was killed inside its fixed memory budget')
                        if name in ('seed', 'warm', 'contracts', 'restore'):
                            print(json.dumps({'mode': mode, 'round': iteration, 'phase': name, 'execExit': process.returncode,
                                              'workerPeakBytes': observation['after']['peakBytes']}), flush=True)
                        return json.loads((arm / filename).read_text(encoding='utf-8'))
                    seeded = action('seed', 'seed.json')
                    identifier = call([DOCKER, 'create', *common, '--network', network, '--hostname', value['apiHost'], '--network-alias', value['apiHost'],
                                       '--user', 'gying', '--memory', str(original['memory']), '--cpus', '4', '--pids-limit', '512',
                                       '--tmpfs', '/tmp:rw,nosuid,size=64m,mode=1777',
                                       '--mount', 'type=volume,source=' + volumes[0] + ',target=/app/data',
                                       '--mount', 'type=volume,source=' + volumes[1] + ',target=/run/gying-ai,readonly',
                                       '--tmpfs', '/app/logs:rw,nosuid,size=16m,uid=10001,gid=10001', '--env-file', str(arm / 'backend.env'),
                                       '--mount', 'type=bind,source=' + str(arm) + ',target=/results',
                                       *(['--mount', 'type=bind,source=' + str(candidate_jar) + ',target=' + JAR + ',readonly'] if candidate_jar and mode == 'candidate' else []),
                                       '--entrypoint', 'java', images['backend'],
                                       *(runtime_options if current_version_diagnostic else policy_options('baseline' if candidate_jar else mode, 'free-ratio', 60000)),
                                       *flight_options, '-Xlog:gc:file=/results/gc.log:time,uptimemillis,level,tags:filecount=1,filesize=8m', '-jar', JAR]).decode().strip()
                    created.append(identifier)
                    owned(identifier, run_id)
                    call([DOCKER, 'start', identifier])
                    clock_ticks = None
                    if args.cpu_diagnostic or research_diagnostic:
                        clock_ticks = int(call([DOCKER, 'exec', identifier, 'getconf', 'CLK_TCK']).decode().strip())
                        if not 1 <= clock_ticks <= 10000:
                            raise RuntimeError('Invalid observed Linux CPU clock frequency')
                    action('ready', 'ready.json')
                    def probe_home(phase):
                        before = mysql_counters(mysql, run_id)
                        requests = action('home-probe', 'home-' + phase + '.json')
                        after = mysql_counters(mysql, run_id)
                        print(json.dumps({'mode': mode, 'round': iteration, 'phase': phase,
                                          'missMs': requests[0]['httpMs'], 'hitMs': requests[1]['httpMs']}), flush=True)
                        return {'requests': requests, 'mysqlBefore': before, 'mysqlAfter': after}
                    if args.application == 'home':
                        cold = probe_home('cold')
                    contract = action('contracts', 'contracts.json')
                    warm = action('warm', 'warm.json', ('--include-previous',) if candidate_jar else (), timeout=600)
                    warm_finished = time.monotonic()
                    warmed_cases = list(WORKER.APPLICATION_KINDS if candidate_jar else WORKER.KINDS)
                    row = {'mode': mode, 'round': iteration, 'seed': seeded, 'contracts': contract, 'beforeIdle': snapshot(identifier, run_id, clock_ticks),
                           'expectedCases': list(WORKER.RECOMMENDATION_KINDS) if args.application == 'recommendation' else warmed_cases, 'idle': [], 'loads': [], 'complete': False}
                    if [item['case'] for item in warm['cases']] != warmed_cases:
                        raise RuntimeError('Not every declared feature was preheated')
                    report['results'].append(row)
                    for period in range(idle_periods):
                        time.sleep(65)
                        row['idle'].append(snapshot(identifier, run_id, clock_ticks))
                        print(json.dumps({'mode': mode, 'round': iteration, 'phase': 'idle', 'period': period + 1, 'memoryBytes': row['idle'][-1]['cgroupMemoryBytes']}), flush=True)
                    if args.application == 'home':
                        time.sleep(max(0, warm_finished + 66 - time.monotonic()))
                        gap = time.monotonic() - warm_finished
                        row['homeProbes'] = {'cold': cold, 'expired': {'minimumGapSeconds': gap, **probe_home('expired')}}
                    concurrency_order = ((1, 2, 4), (2, 4, 1), (4, 1, 2))[iteration - 1] if current_version_diagnostic else (4,)
                    if args.research_jfr:
                        concurrency_order = (1,)
                    workload_cases = ['research'] if research_diagnostic else row['expectedCases']
                    rate_order = research_rates[iteration - 1:] + research_rates[:iteration - 1] if args.research_rate_diagnostic else ()
                    for concurrency in concurrency_order:
                        if research_diagnostic:
                            profiles = [('research', rate) for rate in ((4,) if args.research_jfr else rate_order)]
                        else:
                            scheduled_rate = target_rps if args.capacity_baseline else None
                            profiles = [(kind, scheduled_rate) for kind in workload_cases]
                        for kind, scheduled_rate in profiles:
                            if kind == 'recommendations-personalized':
                                row['syntheticRecommendationProfiles'] = action('recommendation-profiles', 'recommendation-profiles.json', timeout=180)
                            if args.application == 'home':
                                mysql_before = mysql_counters(mysql, run_id)
                            if research_diagnostic:
                                sql_before = mysql_statement_counters(mysql, run_id, value['database'])
                                mysql_before = mysql_counters(mysql, run_id)
                            before = snapshot(identifier, run_id, clock_ticks)
                            extra = ['--case', kind, '--samples', str(samples), '--concurrency', str(concurrency)]
                            if scheduled_rate is not None:
                                extra += ['--target-rps', str(scheduled_rate)]
                            timeout = 1800 if current_version_diagnostic else 600
                            suffix = '-c' + str(concurrency) if current_version_diagnostic else ''
                            if args.research_rate_diagnostic:
                                suffix += '-r' + format(scheduled_rate, 'g').replace('.', '_')
                            result = action('load', 'load-' + kind + suffix + '.json', extra, timeout=timeout)
                            after = snapshot(identifier, run_id, clock_ticks)
                            if args.application == 'home':
                                result['mysqlBefore'] = mysql_before
                                result['mysqlAfter'] = mysql_counters(mysql, run_id)
                                result['mysqlCpuUsec'] = result['mysqlAfter']['cpuUsec'] - mysql_before['cpuUsec']
                            if research_diagnostic:
                                sql_after = mysql_statement_counters(mysql, run_id, value['database'])
                                mysql_after = mysql_counters(mysql, run_id)
                                result['mysqlCpuUsec'] = counter_delta({'cpuUsec': mysql_before['cpuUsec']},
                                                                       {'cpuUsec': mysql_after['cpuUsec']})['cpuUsec']
                                result['sqlStatementDelta'] = counter_delta(sql_before, sql_after)
                            result['backendCpuUsec'] = after['cgroupCpuUsec'] - before['cgroupCpuUsec']
                            result['before'] = before
                            result['after'] = after
                            if clock_ticks is not None:
                                result['cpuAttribution'] = cpu_breakdown(before['processCpu'], after['processCpu'], clock_ticks)
                            if result['backendCpuUsec'] <= 0 or after['memoryEvents']['oom'] != before['memoryEvents']['oom']:
                                raise RuntimeError('Backend fixture counter/OOM gate failed')
                            row['loads'].append(result)
                            print(json.dumps({'mode': mode, 'round': iteration, 'phase': 'load', 'case': kind,
                                              'concurrency': concurrency, 'samples': samples, 'scheduledRps': result.get('scheduledRps'),
                                              'achievedRps': result['achievedRps'], 'dispatchDelayP95Ms': result.get('dispatchDelayP95Ms'),
                                              'p95Ms': result['p95Ms']}), flush=True)
                            (output / 'summary.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
                    row['afterLoad'] = snapshot(identifier, run_id, clock_ticks)
                    fresh = action('contracts', 'contracts-before-restart.json')
                    before_restart = state_snapshot(identifier, run_id)
                    owned(identifier, run_id)
                    call([DOCKER, 'stop', '--time', '20', identifier], timeout=40)
                    if args.research_jfr:
                        (arm / 'active.jfr').rename(arm / 'research.jfr')
                    call([DOCKER, 'start', identifier])
                    action('ready', 'ready-after-restart.json')
                    row['restartRecovery'] = action('restore', 'restore.json', ('--job', fresh['persistedJobId']))
                    if args.application == 'home':
                        row['homeProbes']['restart'] = probe_home('restart')
                        report['homeContracts'] = check_http(report['results'], report['expectedRecentDigest'], samples)
                    after_restart = state_snapshot(identifier, run_id)
                    if after_restart['keySha256'] != before_restart['keySha256']:
                        raise RuntimeError('Fixture restart rotated the encryption key')
                    row['encryptedState'] = {'beforeRestart': before_restart, 'afterRestart': after_restart}
                    row['complete'] = True
                finally:
                    for identifier in reversed(created):
                        try:
                            logs = subprocess.run([DOCKER, 'logs', '--tail', '300', identifier], capture_output=True, timeout=15)
                            (arm / (identifier[:12] + '.log')).write_bytes(logs.stdout + logs.stderr)
                            cleanup(identifier, run_id)
                            report['cleanup'].append({'id': identifier, 'removed': True})
                        except Exception as error:
                            report['cleanup'].append({'id': identifier, 'removed': False, 'error': type(error).__name__})
                    for name in reversed(volumes):
                        try:
                            facts = json.loads(call([DOCKER, 'volume', 'inspect', name]))[0]
                            labels = facts['Labels'] or {}
                            if labels.get('com.gying.fixture') != KIND or labels.get('com.gying.fixture.run') != run_id:
                                raise RuntimeError('Fixture volume ownership differs')
                            if call([DOCKER, 'ps', '-aq', '--filter', 'volume=' + name]).strip():
                                raise RuntimeError('Fixture volume is still referenced')
                            call([DOCKER, 'volume', 'rm', name])
                            report['cleanup'].append({'volume': name, 'removed': True})
                        except Exception as error:
                            report['cleanup'].append({'volume': name, 'removed': False, 'error': type(error).__name__})
                    if network_created:
                        try:
                            facts = json.loads(call([DOCKER, 'network', 'inspect', network]))[0]
                            labels = facts['Labels'] or {}
                            if (not facts['Internal'] or labels.get('com.gying.fixture') != KIND
                                    or labels.get('com.gying.fixture.run') != run_id or facts['Containers']):
                                raise RuntimeError('Fixture network ownership/isolation or remaining references differ')
                            call([DOCKER, 'network', 'rm', network])
                            report['cleanup'].append({'network': network, 'removed': True})
                        except Exception as error:
                            report['cleanup'].append({'network': network, 'removed': False, 'error': type(error).__name__})
        if any(not row['removed'] for row in report['cleanup']):
            raise RuntimeError('A fixture could not be removed safely')
        if identity(inspect(BACKEND)) != original:
            raise RuntimeError('Production backend changed during the experiment')
        if (hashlib.sha256(catalog.read_bytes()).hexdigest() != catalog_sha
                or any(hashlib.sha256(path.read_bytes()).hexdigest() != fingerprints[str(path.relative_to(repo))] for path in scripts)):
            raise RuntimeError('Frozen sources or catalog changed')
        if args.research_jfr:
            report['acceptance'] = research_flight_summary(report['results'][0], output / 'baseline-1/research.jfr', reducer)
        elif args.capacity_baseline:
            report['acceptance'] = capacity_baseline(report['results'], samples, repeats, target_rps, maximum_rps)
        elif args.research_rate_diagnostic:
            report['acceptance'] = research_rate_diagnostic(report['results'], samples, repeats, research_rates)
        else:
            report['acceptance'] = compare(report['results'], samples, repeats, application_work=bool(candidate_jar),
                                           recommendation_work=args.application == 'recommendation')
        if candidate_jar:
            report['acceptance']['comparisonKind'] = args.application + '-work'
        report['complete'] = True
    finally:
        try:
            report['productionChanged'] = identity(inspect(BACKEND)) != original
        except Exception as error:
            report['productionChanged'] = None
            report['productionIdentityCheckError'] = type(error).__name__
            report['complete'] = False
        report['finishedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        (output / 'summary.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    main()
