import argparse
import datetime as dt
from decimal import Decimal
import hashlib
import json
import math
import os
from pathlib import Path
import re
import stat

if __package__:
    from .service_activity_report import COUNTERS, validate
else:
    from service_activity_report import COUNTERS, validate


MAX_FILES = 32
MAX_FILE_BYTES = 256 * 1024
MAX_TOTAL_BYTES = 4 * 1024 * 1024
MAX_WINDOWS = 64
MAX_OUTPUT_BYTES = 256 * 1024
MAX_COUNTER = 10 ** 21 - 1
NANOSECONDS = Decimal(10 ** 9)
REPORT_FIELDS = {'container', 'image', 'startedAt', 'collectedAt', 'windows', 'completeSevenDays', 'limitations'}
WINDOW_FIELDS = {'generation', 'snapshots', 'startEpochMs', 'endEpochMs', 'observedSeconds',
                 'businessBusySeconds', 'businessBusyFraction', 'connectionBusySeconds', 'requestStarts',
                 'includesStart', 'includesStop', 'activeAtEnd', 'connectionsAtEnd', 'emitFailures',
                 'latest', 'maxSummaryGapSeconds'}
SECONDS_FIELDS = ('observedSeconds', 'businessBusySeconds', 'connectionBusySeconds', 'maxSummaryGapSeconds')
RESERVED_NAMES = {'CON', 'PRN', 'AUX', 'NUL'} | {f'{prefix}{number}' for prefix in ('COM', 'LPT')
                                             for number in range(1, 10)}


def check_path(path, directory=False):
    for component in reversed((path, *path.parents)):
        facts = component.lstat()
        if stat.S_ISLNK(facts.st_mode) or getattr(facts, 'st_file_attributes', 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT:
            raise ValueError('Links and Windows reparse points are not accepted')
        if component != path or directory:
            if not stat.S_ISDIR(facts.st_mode):
                raise ValueError('Input root and ancestors must be directories')
        elif not stat.S_ISREG(facts.st_mode):
            raise ValueError('Only regular JSON files are accepted')
    return path.lstat()


def check_root(root):
    if not root.is_absolute():
        raise ValueError('An explicit absolute input root is required')
    root = Path(os.path.abspath(root))
    check_path(root, directory=True)
    if root.is_relative_to(Path(__file__).resolve().parents[2]):
        raise ValueError('Retained receipts and output must remain outside the repository')
    return root


def check_name(name):
    if (not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,119}\.json', name)
            or name.split('.')[0].upper() in RESERVED_NAMES):
        raise ValueError('Use explicit JSON basenames within the input root')
    return name


def unique_pairs(pairs):
    result = {}
    for name, value in pairs:
        if name in result:
            raise ValueError('Duplicate JSON keys are not accepted')
        result[name] = value
    return result


def bounded_integer(text):
    if len(text.lstrip('-')) > 21:
        raise ValueError('JSON integer exceeds the counter bound')
    return int(text)


def reject_constant(text):
    raise ValueError('Non-finite JSON numbers are not accepted')


def seconds(value):
    if type(value) not in (int, float, Decimal):
        raise ValueError('Activity seconds must be finite numbers')
    value = Decimal(str(value))
    if not value.is_finite() or not 0 <= value <= Decimal(MAX_COUNTER) / NANOSECONDS or abs(value.as_tuple().exponent) > 24:
        raise ValueError('Activity seconds exceed the finite nonnegative bound')
    return value


def rounding_bound(value):
    return max(Decimal(str(math.ulp(float(value)))) / 2, Decimal('0.000000001'))


def timestamp(value):
    if not isinstance(value, str) or not re.fullmatch(
            r'\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})', value):
        raise ValueError('Receipt timestamps must include an explicit timezone')
    normalized = re.sub(r'\.(\d{1,9})(?=Z|[+-])', lambda match: '.' + match.group(1)[:6].ljust(6, '0'), value)
    try:
        moment = dt.datetime.fromisoformat(normalized.replace('Z', '+00:00'))
    except ValueError as error:
        raise ValueError('Invalid receipt wall-clock timestamp') from error
    delta = moment - dt.datetime(1970, 1, 1, tzinfo=dt.timezone.utc)
    return Decimal(delta.days * 86400 + delta.seconds) + Decimal(delta.microseconds) / 10 ** 6


def validate_report(report):
    if (type(report) is not dict or set(report) != REPORT_FIELDS
            or not isinstance(report['container'], str) or not re.fullmatch('[0-9a-f]{64}', report['container'])
            or not isinstance(report['image'], str) or not re.fullmatch('sha256:[0-9a-f]{64}', report['image'])
            or type(report['completeSevenDays']) is not bool or type(report['windows']) is not list
            or not 1 <= len(report['windows']) <= MAX_WINDOWS or type(report['limitations']) is not list
            or len(report['limitations']) > 8
            or any(not isinstance(item, str) or len(item) > 1024 for item in report['limitations'])):
        raise ValueError('Unexpected retained source report schema')
    timestamp(report['startedAt'])
    collected = timestamp(report['collectedAt'])
    windows = []
    for source in report['windows']:
        if type(source) is not dict or set(source) != WINDOW_FIELDS:
            raise ValueError('Unexpected retained window schema')
        window = dict(source)
        for name in ('snapshots', 'startEpochMs', 'endEpochMs', 'requestStarts', 'activeAtEnd',
                     'connectionsAtEnd', 'emitFailures'):
            if type(window[name]) is not int or not 0 <= window[name] <= MAX_COUNTER:
                raise ValueError('Window counters must be bounded nonnegative integers')
        if not 1 <= window['snapshots'] <= 12000 or any(type(window[name]) is not bool
                for name in ('includesStart', 'includesStop')):
            raise ValueError('Unexpected window count or phase flags')
        try:
            latest = validate(window['latest'])
        except (TypeError, KeyError, AttributeError, ValueError) as error:
            raise ValueError('Invalid retained activity endpoint') from error
        if (any(value > MAX_COUNTER for value in latest.values() if type(value) is int)
                or any(value > MAX_COUNTER for counters in latest['requests'].values() for value in counters.values())):
            raise ValueError('Endpoint counters exceed the fixed bound')
        if (window['generation'] != latest['generation'] or window['endEpochMs'] != latest['epochMs']
                or window['activeAtEnd'] != latest['active'] or window['connectionsAtEnd'] != latest['connections']
                or window['emitFailures'] != latest['emitFailures']
                or window['includesStop'] != (latest['phase'] == 'stop')
                or window['startEpochMs'] > window['endEpochMs']
                or collected + Decimal('0.001') < Decimal(window['endEpochMs']) / 1000):
            raise ValueError('Window identity, phase or time conflicts with its endpoint')
        for name in SECONDS_FIELDS:
            window[name] = seconds(window[name])
        elapsed = window['observedSeconds']
        tolerance = rounding_bound(elapsed)
        if (elapsed > Decimal(latest['uptimeNs']) / NANOSECONDS + tolerance
                or any(window[name] > elapsed + tolerance for name in SECONDS_FIELDS[1:])
                or window['businessBusySeconds'] > Decimal(latest['busyNs']) / NANOSECONDS + tolerance
                or window['connectionBusySeconds'] > Decimal(latest['connectionBusyNs']) / NANOSECONDS + tolerance
                or window['requestStarts'] > sum(row['started'] for row in latest['requests'].values())):
            raise ValueError('Window accounting exceeds its measured interval or endpoint')
        fraction = window['businessBusyFraction']
        if (not elapsed and fraction is not None) or (elapsed and (fraction is None or seconds(fraction) > 1
                or abs(seconds(fraction) - window['businessBusySeconds'] / elapsed) > Decimal('0.00000000000001'))):
            raise ValueError('Window busy fraction conflicts with its measured interval')
        if window['snapshots'] == 1:
            if (any(window[name] for name in SECONDS_FIELDS) or window['requestStarts']
                    or window['includesStart'] != (latest['phase'] == 'start')):
                raise ValueError('A singleton endpoint cannot contain an observed interval')
        elif elapsed / (window['snapshots'] - 1) > window['maxSummaryGapSeconds'] + tolerance:
            raise ValueError('Summary count and maximum interval are inconsistent')
        window['_firstSeconds'] = Decimal(latest['uptimeNs']) / NANOSECONDS - elapsed
        window['_rounding'] = tolerance
        window['_firstBusy'] = Decimal(latest['busyNs']) / NANOSECONDS - window['businessBusySeconds']
        window['_firstConnection'] = Decimal(latest['connectionBusyNs']) / NANOSECONDS - window['connectionBusySeconds']
        window['_firstRequests'] = sum(row['started'] for row in latest['requests'].values()) - window['requestStarts']
        window['_identity'] = (report['container'], report['image'], report['startedAt'])
        windows.append(window)
    complete = any(window['observedSeconds'] >= 7 * 86400 and window['includesStart']
                   and window['maxSummaryGapSeconds'] <= 90 and not window['emitFailures'] for window in windows)
    if report['completeSevenDays'] != complete:
        raise ValueError('Legacy single-generation seven-day flag is inconsistent')
    return windows


def check_endpoints(windows):
    starts = [window for window in windows if window['includesStart']]
    if starts and any(window['startEpochMs'] != starts[0]['startEpochMs']
            or abs(window['_firstSeconds'] - starts[0]['_firstSeconds']) > window['_rounding'] + starts[0]['_rounding']
            for window in starts[1:]):
        raise ValueError('Conflicting origins for the same generation start')
    endpoints = sorted((window['latest'] for window in windows), key=lambda row: row['uptimeNs'])
    for before, after in zip(endpoints, endpoints[1:]):
        if before['uptimeNs'] == after['uptimeNs']:
            if before != after:
                raise ValueError('Conflicting endpoints at the same monotonic time')
            continue
        if before['phase'] == 'stop' or after['epochMs'] < before['epochMs']:
            raise ValueError('Retained endpoint phase or wall clock moved backwards')
        if any(after[name] < before[name] for name in ('busyNs', 'connectionBusyNs', 'peakActive',
                                                     'peakConnections', 'emitFailures')):
            raise ValueError('Activity cumulative counters moved backwards')
        if any(after[name] - before[name] > after['uptimeNs'] - before['uptimeNs']
               for name in ('busyNs', 'connectionBusyNs')):
            raise ValueError('Activity union grows faster than measured time')
        for key, values in before['requests'].items():
            if key not in after['requests'] or any(after['requests'][key][name] < values[name]
                    for name in COUNTERS - {'active'}):
                raise ValueError('Request cumulative counters moved backwards')
    for window in windows:
        for other in windows:
            same_start = (window['startEpochMs'] == other['startEpochMs']
                          and abs(window['_firstSeconds'] - other['_firstSeconds'])
                          <= window['_rounding'] + other['_rounding'])
            if same_start and (window['_firstRequests'] != other['_firstRequests']
                    or window['includesStart'] != other['includesStart']
                    or any(abs(window[name] - other[name]) > window['_rounding'] + other['_rounding']
                           for name in ('_firstBusy', '_firstConnection'))):
                raise ValueError('Conflicting accounting at a shared window origin')
            endpoint = other['latest']
            difference = window['_firstSeconds'] - Decimal(endpoint['uptimeNs']) / NANOSECONDS
            direction = 1 if difference > window['_rounding'] else -1 if difference < -window['_rounding'] else 0
            if direction and (direction * (window['_firstRequests'] - sum(row['started']
                    for row in endpoint['requests'].values())) < 0
                    or any(direction * (window[first] - Decimal(endpoint[last]) / NANOSECONDS)
                           < -window['_rounding'] for first, last in
                           (('_firstBusy', 'busyNs'), ('_firstConnection', 'connectionBusyNs')))):
                raise ValueError('Inferred aggregate origin conflicts with retained endpoint counters')


def merge_generation(generation, windows):
    if len({window['_identity'][:2] for window in windows}) != 1:
        raise ValueError('Container or image identity changed for a retained generation')
    check_endpoints(windows)
    windows.sort(key=lambda window: (window['_firstSeconds'], -window['latest']['uptimeNs']))
    segments, unknown = [], []
    endpoint = None
    for window in windows:
        latest = window['latest']
        if endpoint is not None and latest['uptimeNs'] <= endpoint['uptimeNs']:
            continue
        uncertain = endpoint is not None and abs(window['_firstSeconds'] - Decimal(endpoint['uptimeNs']) / NANOSECONDS) <= window['_rounding']
        if uncertain:
            if (window['_firstRequests'] != sum(row['started'] for row in endpoint['requests'].values())
                    or any(abs(window[first] - Decimal(endpoint[last]) / NANOSECONDS) > window['_rounding']
                           for first, last in (('_firstBusy', 'busyNs'), ('_firstConnection', 'connectionBusyNs')))):
                raise ValueError('Cannot deduplicate counters at a rounding-uncertain boundary')
            unknown.append({'kind': 'rounding_uncertain_same_generation_boundary', 'generation': generation,
                            'fromEpochMs': endpoint['epochMs'], 'toEpochMs': window['startEpochMs'], 'businessWork': 'unknown'})
        if endpoint is not None and (uncertain or window['_firstSeconds'] + window['_rounding'] < Decimal(endpoint['uptimeNs']) / NANOSECONDS):
            segment = segments[-1]
            segment['observedSeconds'] += Decimal(latest['uptimeNs'] - endpoint['uptimeNs']) / NANOSECONDS
            segment['businessBusySeconds'] += Decimal(latest['busyNs'] - endpoint['busyNs']) / NANOSECONDS
            segment['connectionBusySeconds'] += Decimal(latest['connectionBusyNs'] - endpoint['connectionBusyNs']) / NANOSECONDS
            segment['requestStarts'] += sum(row['started'] for row in latest['requests'].values()) - sum(
                row['started'] for row in endpoint['requests'].values())
            segment['endEpochMs'] = latest['epochMs']
        else:
            if endpoint is not None:
                unknown.append({'kind': 'unobserved_or_rounding_uncertain_same_generation_boundary',
                                'generation': generation, 'fromEpochMs': endpoint['epochMs'],
                                'toEpochMs': window['startEpochMs'], 'businessWork': 'unknown'})
            segments.append({name: window[name] for name in ('startEpochMs', 'endEpochMs', 'observedSeconds',
                            'businessBusySeconds', 'connectionBusySeconds', 'requestStarts')})
        endpoint = latest
    first = windows[0]
    for kind, present in (('missing_start', not first['includesStart']), ('missing_stop_or_unobserved_tail', endpoint['phase'] != 'stop'),
                          ('summary_loss_location_unknown', bool(endpoint['emitFailures'])),
                          ('summary_gap_location_unknown', any(window['maxSummaryGapSeconds'] > 90 for window in windows))):
        if present:
            unknown.append({'kind': kind, 'generation': generation, 'businessWork': 'unknown'})
    drift = max((abs(Decimal(window['endEpochMs'] - window['startEpochMs']) / 1000 - window['observedSeconds'])
                 for window in windows), default=Decimal(0))
    if drift > Decimal('0.002'):
        unknown.append({'kind': 'wall_clock_and_monotonic_duration_differ', 'generation': generation,
                        'maxDifferenceSeconds': drift, 'businessWork': 'unknown'})
    container, image = first['_identity'][:2]
    contexts = sorted({window['_identity'][2] for window in windows}, key=timestamp)
    result = {'generation': generation, 'container': container, 'image': image, 'containerStartedAt': contexts[0],
              'retainedWindows': len(windows), 'maxSnapshotsInOneReceipt': max(window['snapshots'] for window in windows),
              'includesStart': first['includesStart'], 'includesStop': endpoint['phase'] == 'stop',
              'activeAtEnd': endpoint['active'], 'connectionsAtEnd': endpoint['connections'],
              'emitFailures': endpoint['emitFailures'], 'maxSummaryGapSeconds': max(window['maxSummaryGapSeconds'] for window in windows),
              'accountingSegments': segments}
    if len(contexts) > 1:
        result['containerStartedAtContexts'] = contexts
        unknown.append({'kind': 'collection_restart_context_changed', 'generation': generation, 'businessWork': 'unknown'})
    return result, unknown


def merge_reports(reports):
    if not 1 <= len(reports) <= MAX_FILES:
        raise ValueError('Input file count exceeds the fixed budget')
    grouped = {}
    count = 0
    for report in reports:
        for window in validate_report(report):
            count += 1
            if count > MAX_WINDOWS:
                raise ValueError('Retained window count exceeds the fixed budget')
            grouped.setdefault(window['generation'], []).append(window)
    generations, unknown = [], []
    for generation, windows in grouped.items():
        result, gaps = merge_generation(generation, windows)
        generations.append(result)
        unknown.extend(gaps)
    segments = sorted((dict(segment, generation=entry['generation']) for entry in generations
                       for segment in entry['accountingSegments']), key=lambda segment: segment['startEpochMs'])
    frontier = segments[0]
    for segment in segments[1:]:
        if segment['generation'] != frontier['generation']:
            unknown.append({'kind': 'unobserved_cross_generation_boundary', 'fromGeneration': frontier['generation'],
                            'toGeneration': segment['generation'], 'fromEpochMs': frontier['endEpochMs'],
                            'toEpochMs': segment['startEpochMs'],
                            'wallGapSeconds': Decimal(segment['startEpochMs'] - frontier['endEpochMs']) / 1000,
                            'businessWork': 'unknown'})
        if segment['endEpochMs'] > frontier['endEpochMs']:
            frontier = segment
    totals = {name: sum((segment[name] for segment in segments), Decimal(0))
              for name in ('observedSeconds', 'businessBusySeconds', 'connectionBusySeconds')}
    totals['requestStarts'] = sum(segment['requestStarts'] for segment in segments)
    totals['businessBusyFractionOfAccountedTime'] = (totals['businessBusySeconds'] / totals['observedSeconds']
                                                    if totals['observedSeconds'] else None)
    span = Decimal(max(segment['endEpochMs'] for segment in segments) - segments[0]['startEpochMs']) / 1000
    return {'schema': 1, 'service': 'source', 'generations': generations, 'accounted': totals,
            'calendarSpanSeconds': span, 'calendarSpanReachesSevenDays': span >= 7 * 86400,
            'unknownIntervals': unknown, 'canAuthorizeServiceStop': False,
            'limitations': ['Accounting sums per-generation request unions; it is not global busy time or CPU',
                            'Only latest endpoints are retained; original first rows and request trajectories are unavailable',
                            'Summary seconds retain floating-point rounding; inferred origins are not raw nanosecond events',
                            'Request starts include health; gaps and missing tails are unknown, not idle or successful drain',
                            'Calendar span and input single-generation flags do not prove complete cross-generation seven-day coverage',
                            'No backend, drive, publisher, remote completion, service-stop or resource-saving claim is made']}


def load_reports(root, names):
    root = check_root(root)
    if not 1 <= len(names) <= MAX_FILES or len({name.casefold() for name in names}) != len(names):
        raise ValueError('Input filenames must be unique and within the fixed budget')
    reports, inputs, total = [], [], 0
    for name in names:
        path = root / check_name(name)
        facts = check_path(path)
        if facts.st_size > MAX_FILE_BYTES or total + facts.st_size > MAX_TOTAL_BYTES:
            raise ValueError('Input bytes exceed the fixed budget')
        descriptor = os.open(path, os.O_RDONLY | getattr(os, 'O_NOFOLLOW', 0) | getattr(os, 'O_BINARY', 0))
        with os.fdopen(descriptor, 'rb') as handle:
            opened = os.fstat(handle.fileno())
            current = check_path(path)
            if not stat.S_ISREG(opened.st_mode) or (facts.st_dev, facts.st_ino) != (opened.st_dev, opened.st_ino):
                raise ValueError('Input identity changed while opening')
            raw = handle.read(MAX_FILE_BYTES + 1)
            after = os.fstat(handle.fileno())
        final = check_path(path)
        identity = lambda entry: (entry.st_dev, entry.st_ino, entry.st_size, entry.st_mtime_ns)
        if (len(raw) != facts.st_size or len(raw) > MAX_FILE_BYTES
                or any(identity(entry) != identity(facts) for entry in (opened, current, after, final))):
            raise ValueError('Retained input changed during the bounded read')
        total += len(raw)
        reports.append(json.loads(raw.decode('utf-8'), parse_float=Decimal, parse_int=bounded_integer,
                                  parse_constant=reject_constant, object_pairs_hook=unique_pairs))
        inputs.append({'file': name, 'bytes': len(raw), 'sha256': hashlib.sha256(raw).hexdigest(),
                       'legacySingleGenerationSevenDays': reports[-1].get('completeSevenDays')
                       if type(reports[-1]) is dict else None})
    return reports, inputs


def json_number(value):
    if isinstance(value, Decimal):
        return float(value)
    raise TypeError('Unsupported output value')


def main():
    parser = argparse.ArgumentParser(description='Offline retained source accounting; no Docker, raw log reads or stop authorization')
    parser.add_argument('--input-root', required=True, type=Path)
    parser.add_argument('--input', required=True, action='append', dest='inputs')
    parser.add_argument('--output', required=True)
    args = parser.parse_args()
    try:
        root = check_root(args.input_root)
        output = check_name(args.output)
        if output.casefold() in {name.casefold() for name in args.inputs}:
            raise ValueError('Output cannot replace an input receipt')
        reports, inputs = load_reports(root, args.inputs)
        result = {'inputs': inputs, **merge_reports(reports)}
        payload = (json.dumps(result, ensure_ascii=False, indent=2, allow_nan=False, default=json_number) + '\n').encode('utf-8')
        if len(payload) > MAX_OUTPUT_BYTES:
            raise ValueError('Output bytes exceed the fixed budget')
        check_path(root, directory=True)
        descriptor = os.open(root / output, os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, 'O_NOFOLLOW', 0)
                             | getattr(os, 'O_BINARY', 0), 0o600)
        with os.fdopen(descriptor, 'wb') as handle:
            handle.write(payload)
        print(json.dumps({'output': str(root / output), 'inputs': len(inputs), 'generations': len(result['generations']),
                          'requestStarts': result['accounted']['requestStarts'],
                          'unknownIntervals': len(result['unknownIntervals']), 'canAuthorizeServiceStop': False}))
        return 0
    except (OSError, ValueError, TypeError, OverflowError, RecursionError) as error:
        message = str(error) if type(error) is ValueError else type(error).__name__
        parser.exit(2, f'Offline history rejected: {message}\n')


if __name__ == '__main__':
    raise SystemExit(main())
