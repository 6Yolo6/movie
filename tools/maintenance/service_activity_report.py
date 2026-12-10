import argparse
import datetime as dt
import json
from pathlib import Path
import re
import subprocess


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


def extract(raw):
    rows = []
    for line in raw.decode('utf-8', errors='replace').splitlines():
        if not line.startswith('{"event":"service_activity"'):
            continue
        if len(line.encode('utf-8')) > 64 * 1024:
            raise ValueError('Activity summary exceeds the byte budget')
        rows.append(validate(json.loads(line)))
    return rows


def summarize(rows):
    if not rows:
        raise ValueError('No valid source activity summaries are available')
    generations = {}
    for row in rows:
        generations.setdefault(row['generation'], []).append(row)
    windows = []
    for generation, snapshots in generations.items():
        first, last = snapshots[0], snapshots[-1]
        max_gap = 0
        for before, after in zip(snapshots, snapshots[1:]):
            if any(after[name] < before[name] for name in ('uptimeNs', 'busyNs', 'connectionBusyNs', 'emitFailures')):
                raise ValueError('Activity cumulative counters moved backwards')
            max_gap = max(max_gap, after['uptimeNs'] - before['uptimeNs'])
            for key, values in before['requests'].items():
                if key not in after['requests'] or any(after['requests'][key][name] < values[name]
                        for name in COUNTERS - {'active'}):
                    raise ValueError('Request cumulative counters moved backwards')
        elapsed = last['uptimeNs'] - first['uptimeNs']
        busy = last['busyNs'] - first['busyNs']
        windows.append({'generation': generation, 'snapshots': len(snapshots), 'startEpochMs': first['epochMs'],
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
    facts = json.loads(subprocess.check_output(['docker', 'inspect', 'gying-movie-gying-source-1']))[0]
    identifier = facts['Id']
    if not facts['State']['Running'] or not re.fullmatch('[0-9a-f]{64}', identifier):
        raise ValueError('Source service is not running')
    result = subprocess.run(['docker', 'logs', '--tail', '12000', identifier], capture_output=True, timeout=20)
    if result.returncode or len(result.stdout) + len(result.stderr) > 64 * 1024 * 1024:
        raise RuntimeError('Bounded source activity log read failed')
    rows = extract(result.stdout)
    current = json.loads(subprocess.check_output(['docker', 'inspect', 'gying-movie-gying-source-1']))[0]
    if any(facts[name] != current[name] for name in ('Id', 'Image')) or facts['State']['StartedAt'] != current['State']['StartedAt']:
        raise RuntimeError('Source identity changed during the observation')
    return {'container': identifier, 'image': facts['Image'], 'startedAt': facts['State']['StartedAt'],
            'collectedAt': dt.datetime.now(dt.timezone.utc).isoformat(), **summarize(rows)}


def main():
    parser = argparse.ArgumentParser(description='Read only allowlisted aggregate source activity; never export raw business logs')
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    result = collect()
    with args.output.open('x', encoding='utf-8') as handle:
        handle.write(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({'output': str(args.output), 'windows': len(result['windows']),
                      'completeSevenDays': result['completeSevenDays']}, ensure_ascii=False))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
