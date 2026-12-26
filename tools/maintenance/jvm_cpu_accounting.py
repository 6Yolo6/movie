"""Bounded Linux process/thread CPU accounting; diagnostic data is not a performance gate."""
import re


READ_PROCESS_CPU = 'printf "[process]\\n"; IFS= read -r line < /proc/1/stat || exit 1; printf "%s\\n" "$line"; printf "[threads]\\n"; for task in /proc/1/task/[0-9]*; do IFS= read -r line < "$task/stat" || continue; printf "%s\\n" "$line"; done'
ROLES = ('compiler', 'gc', 'vm', 'http', 'other')


def cpu_role(name):
    if re.match(r'^C[12] Compiler', name):
        return 'compiler'
    if name.startswith(('GC Thread#', 'G1 ')):
        return 'gc'
    if name == 'VM Thread':
        return 'vm'
    if name.startswith('http-nio-'):
        return 'http'
    return 'other'


def parse_stat(line):
    if len(line) > 4096:
        raise ValueError('Process stat exceeds the diagnostic budget')
    match = re.fullmatch(r'([1-9][0-9]{0,7}) \(([^\r\n]*)\) (.*)', line)
    if not match:
        raise ValueError('Unexpected process stat format')
    values = match.group(3).split()
    if len(values) < 20 or not re.fullmatch('[A-Za-z]', values[0]):
        raise ValueError('Required process stat fields are absent')
    if any(not values[index].isdecimal() for index in (11, 12, 19)):
        raise ValueError('Invalid CPU or process-start counter')
    return {'id': match.group(1), 'role': cpu_role(match.group(2)),
            'userJiffies': int(values[11]), 'systemJiffies': int(values[12]), 'startJiffies': int(values[19])}


def parse_process_cpu(text):
    if len(text.encode('utf-8')) > 256 * 1024:
        raise ValueError('Process CPU payload exceeds the diagnostic budget')
    lines = text.splitlines()
    if len(lines) < 4 or lines[0] != '[process]' or lines[2] != '[threads]':
        raise ValueError('Required CPU sections are absent')
    process = parse_stat(lines[1])
    if process['id'] != '1' or not 1 <= len(lines[3:]) <= 512:
        raise ValueError('Only a bounded PID1 process is permitted')
    threads = {}
    for line in lines[3:]:
        thread = parse_stat(line)
        if thread['id'] in threads:
            raise ValueError('Duplicate thread CPU counter')
        threads[thread['id']] = thread
    if '1' not in threads or threads['1']['startJiffies'] != process['startJiffies']:
        raise ValueError('PID1 main-thread identity differs')
    return {'process': process, 'threads': threads}


def cpu_delta(before, after):
    if before['id'] != after['id'] or before['startJiffies'] != after['startJiffies']:
        raise ValueError('Process or thread identity changed')
    differences = [after[key] - before[key] for key in ('userJiffies', 'systemJiffies')]
    if min(differences) < 0:
        raise ValueError('CPU counters reset')
    return sum(differences)


def cpu_breakdown(before, after, clock_ticks):
    if type(clock_ticks) is not int or not 1 <= clock_ticks <= 10000:
        raise ValueError('An observed Linux clock frequency is required')
    total = cpu_delta(before['process'], after['process'])
    roles = dict.fromkeys(ROLES, 0)
    matched = set()
    for identifier in before['threads'].keys() & after['threads'].keys():
        previous, current = before['threads'][identifier], after['threads'][identifier]
        if previous['startJiffies'] != current['startJiffies'] or previous['role'] != current['role']:
            continue
        roles[current['role']] += cpu_delta(previous, current)
        matched.add(identifier)
    return {'clockTicksPerSecond': clock_ticks, 'processCpuSeconds': total / clock_ticks,
            'threadCpuSeconds': {role: value / clock_ticks for role, value in roles.items()},
            'accountingDifferenceSeconds': (total - sum(roles.values())) / clock_ticks,
            'matchedThreads': len(matched), 'unmatchedBeforeThreads': len(before['threads'].keys() - matched),
            'unmatchedAfterThreads': len(after['threads'].keys() - matched),
            'limitations': ['Only matching thread identities contribute to thread attribution',
                            'Exited/new threads and non-atomic reads remain in the accounting difference',
                            'Process/thread clocks exclude counter-probe child processes; cgroup CPU remains the gate',
                            'CPU clocks are observed separately from compiler elapsed time; no subtraction or gate override']}
