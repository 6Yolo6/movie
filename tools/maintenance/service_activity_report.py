import argparse
import datetime as dt
import io
import subprocess
import json
from pathlib import Path
import re


ROUTES = {'health', 'recent', 'weekly-popular', 'catalog', 'resources', 'torrent-file', 'bt', 'search',
          'series', 'my-resources', 'account', 'movie', 'ingest', 'poster', 'publish', 'update', 'other'}
COUNTERS = {'started', 'finished', 'active', 'peak', 'complete', 'aborted', 'error', '2xx', '3xx', '4xx',
            '5xx', 'other', 'durationNs', 'maxDurationNs'}
ROOT_COUNTERS = {'epochMs', 'uptimeNs', 'busyNs', 'connectionBusyNs', 'active', 'peakActive',
                 'connections', 'peakConnections', 'emitFailures'}


def validate(row):
    expected = {'event', 'schema', 'service', 'generation', 'phase', 'requests'} | ROOT_COUNTERS
    if (set(row) != expected or row['event'] != 'service_activity' or row['schema'] != 1 or row['service'] != 'source'
            or not re.fullmatch('[0-9a-f]{32}', row['generation']) or row['phase'] not in ('start', 'sample', 'stop')):
        raise ValueError('Unexpected source activity schema')
    for name in ROOT_COUNTERS:
        if type(row[name]) is not int or row[name] < 0:
            raise ValueError('Activity counters must be nonnegative integers')
    if row['busyNs'] > row['uptimeNs'] or row['connectionBusyNs'] > row['uptimeNs']:
        raise ValueError('Activity union exceeds the measured lifetime')
    if row['active'] > row['peakActive'] or row['connections'] > row['peakConnections']:
        raise ValueError('Current activity exceeds the observed peak')
    if type(row['requests']) is not dict or len(row['requests']) > 51:
        raise ValueError('Activity route cardinality exceeds the bound')
    for key, values in row['requests'].items():
        method, separator, route = key.partition(':')
        if not separator or method not in ('GET', 'POST', 'OTHER') or route not in ROUTES or set(values) != COUNTERS:
            raise ValueError('Unexpected activity route labels or counters')
        if any(type(value) is not int or value < 0 for value in values.values()):
            raise ValueError('Request counters must be nonnegative integers')
        if (values['started'] != values['finished'] + values['active']
                or values['finished'] != sum(values[name] for name in ('complete', 'aborted', 'error'))
                or values['finished'] != sum(values[name] for name in ('2xx', '3xx', '4xx', '5xx', 'other'))
                or values['active'] > values['peak'] or values['maxDurationNs'] > values['durationNs']):
            raise ValueError('Request activity accounting is inconsistent')
    return row


def snapshots(lines):
    for line in lines:
        if not line.startswith(b'{"event":"service_activity"'):
            continue
        if len(line.rstrip(b'\r\n')) > 64 * 1024:
            raise ValueError('Activity summary exceeds the byte budget')
        try:
            row = json.loads(line)
        except (UnicodeDecodeError, json.JSONDecodeError):
            raise ValueError('Invalid activity JSON') from None
        yield validate(row)


def extract(raw):
    # List compatibility for existing offline fixtures. Live collection streams instead.
    return list(snapshots(io.BytesIO(raw)))


def summarize(rows):
    # Only endpoints and the largest adjacent gap are needed per generation.
    generations = {}
    for row in rows:
        generation = row['generation']
        if generation not in generations:
            generations[generation] = (row, row, 1, 0)
            continue
        first, previous, count, max_gap = generations[generation]
        if any(row[name] < previous[name] for name in ('uptimeNs', 'busyNs', 'connectionBusyNs', 'emitFailures')):
            raise ValueError('Activity cumulative counters moved backwards')
        for key, values in previous['requests'].items():
            if key not in row['requests'] or any(row['requests'][key][name] < values[name]
                                                 for name in COUNTERS - {'active'}):
                raise ValueError('Request cumulative counters moved backwards')
        gap = row['uptimeNs'] - previous['uptimeNs']
        generations[generation] = (first, row, count + 1, max(max_gap, gap))
    if not generations:
        raise ValueError('No valid source activity summaries are available')
    windows = []
    for generation, (first, last, count, max_gap) in generations.items():
        elapsed = last['uptimeNs'] - first['uptimeNs']
        busy = last['busyNs'] - first['busyNs']
        windows.append({'generation': generation, 'snapshots': count, 'startEpochMs': first['epochMs'],
                        'endEpochMs': last['epochMs'], 'observedSeconds': elapsed / 1e9,
                        'businessBusySeconds': busy / 1e9, 'businessBusyFraction': busy / elapsed if elapsed else None,
                        'connectionBusySeconds': (last['connectionBusyNs'] - first['connectionBusyNs']) / 1e9,
                        'requestStarts': sum(row['started'] for row in last['requests'].values())
                                         - sum(row['started'] for row in first['requests'].values()),
                        'includesStart': first['phase'] == 'start', 'includesStop': last['phase'] == 'stop',
                        'activeAtEnd': last['active'], 'connectionsAtEnd': last['connections'],
                        'emitFailures': last['emitFailures'], 'latest': last})
        windows[-1]['maxSummaryGapSeconds'] = max_gap / 1e9
    return {'windows': windows, 'completeSevenDays': any(window['observedSeconds'] >= 7 * 86400
             and window['includesStart'] and window['maxSummaryGapSeconds'] <= 90
             and not window['emitFailures'] for window in windows),
            'limitations': ['Only source process lifetime and non-health request unions are observed',
                            'Log rotation, restarts or output failures can leave gaps; a missing generation is not zero work',
                            'Source busy time does not include backend, drives, publisher or remote work after this API returns',
                            'This report cannot authorize stopping resident services']}


def collect():
    if __package__:
        from .bounded_service_logs import read_report
    else:
        from bounded_service_logs import read_report
    report = read_report('gying-movie-gying-source-1', lambda lines: summarize(snapshots(lines)))
    return {**report, 'collectedAt': dt.datetime.now(dt.timezone.utc).isoformat()}


def main():
    parser = argparse.ArgumentParser(description='Read only allowlisted aggregate source activity; never export raw business logs')
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    try:
        result = collect()
    except subprocess.TimeoutExpired:
        parser.error('Docker inspection timed out')
    with args.output.open('x', encoding='utf-8') as handle:
        handle.write(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({'output': str(args.output), 'windows': len(result['windows']),
                      'completeSevenDays': result['completeSevenDays']}, ensure_ascii=False))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
