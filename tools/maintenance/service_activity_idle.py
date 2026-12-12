"""Measure conservative source quiescence from bounded allowlisted snapshots; never stop a service."""
import argparse
import datetime as dt
import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import threading

if __package__:
    from .service_activity_report import COUNTERS, ROOT_COUNTERS, validate
    from .service_activity_history import check_name, check_root, unique_pairs, bounded_integer, reject_constant
else:
    from service_activity_report import COUNTERS, ROOT_COUNTERS, validate
    from service_activity_history import check_name, check_root, unique_pairs, bounded_integer, reject_constant


CONTAINER = 'gying-movie-gying-source-1'
PREFIX = b'{"event":"service_activity"'
MAX_LOG_BYTES = 64 * 1024 ** 2
MAX_ROWS = 12000
MAX_ROW_BYTES = 64 * 1024
MAX_OUTPUT_BYTES = 256 * 1024
MAX_ARCHIVE_BYTES = 256 * 1024
MAX_COUNTER = 10 ** 21 - 1
GAP_NANOS = 90 * 10 ** 9
GRACE_SECONDS = (300, 900, 3600)


def decode(raw):
    if len(raw) > MAX_LOG_BYTES:
        raise ValueError('The log byte budget was exceeded')
    offset, accepted = 0, 0
    while offset < len(raw):
        end = raw.find(b'\n', offset)
        if end < 0:
            end = len(raw)
        next_offset = min(end + 1, len(raw))
        if raw.startswith(PREFIX, offset):
            if next_offset - offset > MAX_ROW_BYTES or accepted >= MAX_ROWS:
                raise ValueError('The allowlisted snapshot budget was exceeded')
            content = raw[offset:next_offset]
            row = validate(json.loads(content, object_pairs_hook=unique_pairs,
                parse_int=bounded_integer, parse_float=reject_constant, parse_constant=reject_constant))
            if type(row['schema']) is not int:
                raise ValueError('The schema version must be an integer')
            if any(row[name] > MAX_COUNTER for name in ROOT_COUNTERS) or any(
                    value > MAX_COUNTER for counters in row['requests'].values() for value in counters.values()):
                raise ValueError('An activity counter exceeded its declared bound')
            accepted += 1
            yield row, content
        offset = next_offset


def transition(before, after):
    elapsed = after['uptimeNs'] - before['uptimeNs']
    if elapsed <= 0 or before['phase'] == 'stop' or after['phase'] == 'start':
        raise ValueError('The snapshot lifetime or phase order differs')
    for name in ('busyNs', 'connectionBusyNs', 'emitFailures', 'peakActive', 'peakConnections'):
        if after[name] < before[name]:
            raise ValueError('A cumulative source counter moved backwards')
    for key, counters in before['requests'].items():
        if key not in after['requests'] or any(after['requests'][key][name] < counters[name]
                for name in COUNTERS - {'active'}):
            raise ValueError('A cumulative route counter moved backwards')
    busy = after['busyNs'] - before['busyNs']
    connections = after['connectionBusyNs'] - before['connectionBusyNs']
    if busy > elapsed or connections > elapsed:
        raise ValueError('A measured union exceeds its interval')
    starts = sum(value['started'] for value in after['requests'].values()) - sum(
        value['started'] for value in before['requests'].values())
    finishes = sum(value['finished'] for value in after['requests'].values()) - sum(
        value['finished'] for value in before['requests'].values())
    uncertain = elapsed > GAP_NANOS or before['emitFailures'] != 0 or after['emitFailures'] != 0
    quiescent = (not uncertain and starts == 0 and finishes == 0 and busy == 0 and connections == 0
        and before['active'] == after['active'] == before['connections'] == after['connections'] == 0
        and not any(value['active'] for value in before['requests'].values())
        and not any(value['active'] for value in after['requests'].values()))
    return elapsed, uncertain, quiescent


def bounded_output(arguments, limit=MAX_LOG_BYTES, timeout=20):
    output = bytearray()
    failures = []
    count = 0
    lock = threading.Lock()
    with subprocess.Popen(arguments, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0) as process:
        def consume(stream, retain):
            nonlocal count
            try:
                while True:
                    chunk = stream.read(65536)
                    if not chunk:
                        return
                    with lock:
                        count += len(chunk)
                        if count > limit:
                            raise ValueError('The streamed source log byte budget was exceeded')
                        if retain:
                            output.extend(chunk)
            except Exception as failure:
                with lock:
                    failures.append(failure)
                if process.poll() is None:
                    process.kill()

        readers = [threading.Thread(target=consume, args=(process.stdout, True), daemon=True),
                   threading.Thread(target=consume, args=(process.stderr, False), daemon=True)]
        for reader in readers:
            reader.start()
        try:
            process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)
            raise ValueError('The bounded source log reader timed out') from None
        finally:
            for reader in readers:
                reader.join(timeout=5)
        if any(reader.is_alive() for reader in readers):
            raise ValueError('The bounded source log reader did not close its streams')
        if failures:
            raise ValueError('The streamed source log read failed') from failures[0]
        if process.returncode:
            raise ValueError('The bounded source log command failed')
    return output


def analyze(pairs):
    previous = None
    windows, runs, unknown = [], [], []
    seen = set()
    digest = hashlib.sha256()
    archive = io.BytesIO()
    snapshot_bytes = 0
    row_count = 0
    current_run = None
    clock_jumps = 0
    max_clock_step_difference = 0
    with gzip.GzipFile(fileobj=archive, mode='wb', mtime=0) as compressed:
        for row, content in pairs:
            row_count += 1
            if row_count > MAX_ROWS:
                raise ValueError('The snapshot count budget was exceeded')
            digest.update(content)
            compressed.write(content)
            snapshot_bytes += len(content)
            if snapshot_bytes > MAX_LOG_BYTES or archive.tell() > MAX_ARCHIVE_BYTES:
                raise ValueError('The retained snapshot archive exceeded its bounded budget')
            if previous is None or row['generation'] != previous['generation']:
                if len(windows) >= 64:
                    raise ValueError('The retained generation budget was exceeded')
                if row['generation'] in seen:
                    raise ValueError('Source generations must be contiguous in the retained log')
                if previous is not None:
                    unknown.append(dict(kind='generation_boundary', beforeGeneration=previous['generation'],
                        afterGeneration=row['generation'], durationNs=None))
                seen.add(row['generation'])
                windows.append(dict(generation=row['generation'], firstRow=row_count, lastRow=row_count,
                    startEpochMs=row['epochMs'], endEpochMs=row['epochMs'], firstUptimeNs=row['uptimeNs'],
                    lastUptimeNs=row['uptimeNs'], includesStart=row['phase'] == 'start', includesStop=row['phase'] == 'stop',
                    observedNs=0, quiescentNs=0, occupiedOrUnresolvedNs=0, unknownGapNs=0))
                current_run = None
            else:
                elapsed, uncertain, quiescent = transition(previous, row)
                window = windows[-1]
                clock_step_difference = elapsed - (row['epochMs'] - previous['epochMs']) * 1000000
                max_clock_step_difference = max(max_clock_step_difference, abs(clock_step_difference))
                if abs(clock_step_difference) > 1000000:
                    clock_jumps += 1
                window['observedNs'] += elapsed
                if uncertain:
                    window['unknownGapNs'] += elapsed
                    unknown.append(dict(kind='summary_gap_or_output_loss', generation=row['generation'],
                        firstRow=row_count - 1, lastRow=row_count, durationNs=elapsed))
                    current_run = None
                elif quiescent:
                    window['quiescentNs'] += elapsed
                    if current_run is None:
                        current_run = dict(generation=row['generation'], firstRow=row_count - 1, lastRow=row_count,
                            startEpochMs=previous['epochMs'], endEpochMs=row['epochMs'],
                            startUptimeNs=previous['uptimeNs'], endUptimeNs=row['uptimeNs'], durationNs=elapsed)
                        runs.append(current_run)
                    else:
                        current_run.update(lastRow=row_count, endEpochMs=row['epochMs'], endUptimeNs=row['uptimeNs'],
                            durationNs=current_run['durationNs'] + elapsed)
                else:
                    window['occupiedOrUnresolvedNs'] += elapsed
                    current_run = None
                window.update(lastRow=row_count, endEpochMs=row['epochMs'], lastUptimeNs=row['uptimeNs'],
                              includesStop=row['phase'] == 'stop')
            previous = row
    if row_count < 2:
        raise ValueError('At least two valid source snapshots are required')
    archived = archive.getvalue()
    if len(archived) > MAX_ARCHIVE_BYTES:
        raise ValueError('The complete compressed snapshot budget was exceeded')
    for window in windows:
        difference = (window['lastUptimeNs'] - window['firstUptimeNs']) - (window['endEpochMs'] - window['startEpochMs']) * 1000000
        if abs(difference) > 1000000:
            unknown.append(dict(kind='wall_clock_and_monotonic_duration_differ', generation=window['generation'],
                                differenceNs=difference, businessWork='unknown'))
        if not window['includesStart']:
            unknown.append(dict(kind='missing_start', generation=window['generation'], durationNs=None))
        if not window['includesStop']:
            unknown.append(dict(kind='unobserved_tail', generation=window['generation'], durationNs=None))
    observed = sum(window['observedNs'] for window in windows)
    idle = sum(window['quiescentNs'] for window in windows)
    report = dict(schema=1, service='source', snapshots=row_count, windows=windows, quiescentRuns=runs,
        observedNs=observed, quiescentNs=idle, quiescentFraction=idle / observed if observed else None,
        longestQuiescentRunNs=max((run['durationNs'] for run in runs), default=0),
        opportunities=[dict(graceSeconds=seconds,
            episodes=sum(run['durationNs'] > seconds * 10 ** 9 for run in runs),
            quiescentAfterGraceNs=sum(max(0, run['durationNs'] - seconds * 10 ** 9) for run in runs)) for seconds in GRACE_SECONDS],
        unknownIntervals=unknown, snapshotBytes=snapshot_bytes, snapshotSha256=digest.hexdigest(),
        wallClockStepDifferences=dict(intervalsOverOneMillisecond=clock_jumps,
                                     maximumAbsoluteDifferenceNs=max_clock_step_difference),
        archiveBytes=len(archived), archiveSha256=hashlib.sha256(archived).hexdigest(),
        canAuthorizeServiceStop=False, netResourceSavingsProven=False, productionReady=False,
        limitations=['Only intervals with unchanged request counters and zero active/connection unions are quiescent',
            'Nonquiescent minute buckets are not exact busy duration or request timestamps',
            'Cold starts, account/session recovery, remote work, CPU and memory-time savings remain unverified',
            'Wall-clock endpoints only locate intervals; durations use original monotonic counters',
            'Missing starts, tails, generation boundaries and gaps are unknown, never idle'])
    if len(json.dumps(report, ensure_ascii=False, indent=2).encode()) > MAX_OUTPUT_BYTES:
        raise ValueError('The complete idle report exceeded its bounded output budget')
    return report, archived


def execute(arguments, timeout=30):
    return subprocess.run(arguments, check=True, capture_output=True, timeout=timeout).stdout


def identity():
    template = '{"id":{{json .Id}},"image":{{json .Image}},"startedAt":{{json .State.StartedAt}},"running":{{json .State.Running}}}'
    facts = json.loads(execute(['docker', 'inspect', '--format', template, CONTAINER]))
    if (facts.get('running') is not True or not re.fullmatch('[a-f0-9]{64}', facts.get('id', ''))
            or not re.fullmatch('sha256:[a-f0-9]{64}', facts.get('image', ''))):
        raise ValueError('Use the declared running source instance')
    return facts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--run', action='store_true')
    args = parser.parse_args()
    root = check_root(args.output.parent)
    name = check_name(args.output.name)
    output = root / name
    archive_path = root / (name.removesuffix('.json') + '.snapshots.jsonl.gz')
    if output.exists() or archive_path.exists():
        raise ValueError('Never replace retained idle reports or snapshots')
    print(json.dumps(dict(mode='run' if args.run else 'plan', maxLogBytes=MAX_LOG_BYTES,
        maxSnapshots=MAX_ROWS, maxReportBytes=MAX_OUTPUT_BYTES, maxCompressedSnapshotBytes=MAX_ARCHIVE_BYTES,
        graceSeconds=list(GRACE_SECONDS), mutatesProduction=False, canAuthorizeServiceStop=False)), flush=True)
    if not args.run:
        return 0
    before = identity()
    raw = bounded_output(['docker', 'logs', '--tail', str(MAX_ROWS), before['id']])
    report, archived = analyze(decode(raw))
    if identity() != before:
        raise ValueError('Source identity changed during the idle audit')
    report.update(container=before, collectedAt=dt.datetime.now(dt.timezone.utc).isoformat(),
        toolSha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(), snapshotArchive=archive_path.name)
    content = (json.dumps(report, ensure_ascii=False, indent=2) + '\n').encode()
    if len(content) > MAX_OUTPUT_BYTES:
        raise ValueError('The final idle report exceeded its bounded output budget')
    with archive_path.open('xb') as stream:
        stream.write(archived)
    with output.open('xb') as stream:
        stream.write(content)
    print(json.dumps(dict(output=str(output), snapshots=report['snapshots'], observedNs=report['observedNs'],
        quiescentNs=report['quiescentNs'], longestQuiescentRunNs=report['longestQuiescentRunNs'],
        canAuthorizeServiceStop=False, productionReady=False)), flush=True)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
