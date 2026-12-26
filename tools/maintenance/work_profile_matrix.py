"""Validate the common Java workload contract before computing paired ratios."""

import math


def validate_matrix(rows, case_names, *, repeats, samples, allow_subset=False):
    if type(repeats) is not int or not 1 <= repeats <= 3 or len(rows) != 2 * repeats:
        raise ValueError('Expected one to three complete comparison pairs')
    if type(samples) is not int or not 10 <= samples <= 1000:
        raise ValueError('Invalid sample count')
    expected = {(i, mode) for i in range(1, repeats + 1) for mode in ('baseline', 'candidate')}
    if {(row['round'], row['mode']) for row in rows} != expected:
        raise ValueError('Missing, duplicate or out-of-range comparison arm')

    first = rows[0]
    names = tuple(request['case'] for request in first['requests'])
    selected = tuple(name for name in case_names if name in names) if allow_subset else tuple(case_names)
    if not names or names != selected:
        raise ValueError('Unexpected workload selection or order')
    for row in rows:
        if (row['complete'] is not True or row['samples'] != samples
                or any(row[key] != first[key] for key in ('requests', 'rows', 'java', 'warmupRounds'))
                or tuple(case['case'] for case in row['cases']) != names):
            raise ValueError('All arms and rounds must use the same complete workload')
        for case in row['cases']:
            if (case.get('failures') != 0 or case.get('successful') != samples
                    or case.get('samples') != samples or case.get('responsesChecked') != samples
                    or not isinstance(case.get('responseDigest'), str) or not case['responseDigest'].strip()):
                raise ValueError('Missing successful work or response evidence')
            for key in ('p95Ms', 'processCpuMsPerRequest', 'threadAllocatedBytesPerRequest'):
                value = case.get(key)
                if type(value) not in (int, float) or not math.isfinite(value) or value <= 0:
                    raise ValueError('Invalid measurement: ' + key)
    return names
