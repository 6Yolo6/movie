"""Aggregate only fixed QQ/web search completion fields from an explicit UTC window."""
import argparse
import datetime as dt
import json
from pathlib import Path
import re

if __package__:
    from .bounded_service_logs import read_report
else:
    from bounded_service_logs import read_report

STAGES = frozenset("""
    library_lookup library_resources tmdb_candidates gying_candidates expand_candidates
    tmdb_metadata tmdb_selected_metadata resource_discovery discovery_enqueue discovery_execute
    discovery_candidate_load discovery_candidate_validation pre_reply_check transfer
    material_reply material_selection
""".split())
STATUSES = frozenset("""
    ERROR REJECTED EXPIRED BLOCKED AMBIGUOUS RATE_LIMITED NO_METADATA NO_RESOURCE
    RESOURCE_SELECTION LIBRARY_RESOURCE SUCCEEDED TRAILER UNSUPPORTED_PROVIDER
    MATERIAL MATERIAL_SELECTION MATERIAL_FILTER
""".split())
MARKER = b'event=qq_search_completed'
EVENT = re.compile(rb'\bQqBotServiceImpl\s+:\s+event=qq_search_completed status=([A-Z_]{1,40}) '
                   rb'elapsed_ms=([0-9]{1,10}) stages_ms=\{([^{}]*)\} stage_calls=\{([^{}]*)\}$')
PAIR = re.compile(rb'([a-z_]{1,48})=([0-9]{1,10})')


def parse_map(raw):
    values = {}
    if raw:
        for part in raw.split(b', '):
            match = PAIR.fullmatch(part)
            if not match:
                raise ValueError('Malformed search stage')
            name = match[1].decode('ascii')
            if name not in STAGES or name in values:
                raise ValueError('Unknown or duplicate search stage')
            values[name] = int(match[2])
    return values


def summarize(lines):
    totals = {}
    stages = {}
    slow_ms = elapsed_ms = events = slow = 0
    for line in lines:
        if MARKER not in line:
            continue
        if len(line) > 8192 or line.count(MARKER) != 1:
            raise ValueError('Invalid search event size or framing')
        match = EVENT.search(line.rstrip(b'\r\n'))
        if not match or match[1].decode('ascii') not in STATUSES:
            raise ValueError('Unexpected search completion schema')
        status = match[1].decode('ascii')
        elapsed = int(match[2])
        durations, calls = parse_map(match[3]), parse_map(match[4])
        if durations.keys() != calls.keys() or any(count < 1 for count in calls.values()):
            raise ValueError('Inconsistent search stage calls')
        events += 1
        elapsed_ms += elapsed
        if elapsed >= 10_000:
            slow += 1
            slow_ms += elapsed
        group = totals.setdefault(status, dict(events=0, elapsedMs=0, maxMs=0, atLeast10s=0))
        group['events'] += 1
        group['elapsedMs'] += elapsed
        group['maxMs'] = max(group['maxMs'], elapsed)
        group['atLeast10s'] += int(elapsed >= 10_000)
        for stage, duration in durations.items():
            row = stages.setdefault(status, {}).setdefault(
                stage, dict(events=0, calls=0, repeatedEvents=0, totalMs=0, maxEventMs=0))
            row['events'] += 1
            row['calls'] += calls[stage]
            row['repeatedEvents'] += int(calls[stage] > 1)
            row['totalMs'] += duration
            row['maxEventMs'] = max(row['maxEventMs'], duration)
    return {'events': events, 'elapsedMs': elapsed_ms, 'atLeast10s': slow, 'atLeast10sMs': slow_ms,
            'byStatus': totals, 'stagesByStatus': stages,
            'limitations': ['Shared QQ and web service events include probes unless excluded by window.',
                            'Stages can overlap or nest. Never add them to estimate request latency.',
                            'Completion labels do not establish transfer success. Missing logs are not zero traffic.']}


def collect(since, until):
    if not all(re.fullmatch(r'[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z', t)
               for t in (since, until)):
        raise ValueError('Expected UTC times in YYYY-MM-DDTHH:MM:SSZ format')
    try:
        begin, end = [dt.datetime.strptime(v, '%Y-%m-%dT%H:%M:%SZ').replace(tzinfo=dt.timezone.utc)
                      for v in (since, until)]
    except ValueError:
        raise ValueError('Expected UTC times in YYYY-MM-DDTHH:MM:SSZ format') from None
    if begin >= end or end > dt.datetime.now(dt.timezone.utc):
        raise ValueError('Use a completed, positive interval')
    result = read_report('gying-movie-backend-1', summarize, window=(since, until))
    # Docker timestamps can have nanoseconds. Require the first complete second after start.
    match = re.fullmatch(r'([0-9-]+T[0-9:]+)(?:\.([0-9]+))?Z', result['startedAt'])
    if not match:
        raise ValueError('Unexpected service start time')
    started = dt.datetime.fromisoformat(match[1]).replace(tzinfo=dt.timezone.utc)
    if int(match[2] or '0'):
        started += dt.timedelta(seconds=1)
    if begin < started:
        raise ValueError('Requested window predates this backend start')
    return {'schema': 1, 'since': since, 'until': until, **result}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--since', required=True)
    parser.add_argument('--until', required=True)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    result = collect(args.since, args.until)
    with args.output.open('x', encoding='utf-8') as handle:
        json.dump(result, handle, indent=2, sort_keys=True)
        handle.write('\n')
    print(json.dumps({key: result[key] for key in ('events', 'elapsedMs', 'atLeast10s')}))


if __name__ == '__main__':
    main()
