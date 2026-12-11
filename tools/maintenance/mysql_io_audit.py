"""Bounded read-only MySQL Windows fault audit; never exports SQL or raw log messages."""

import argparse
import collections
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import stat


MAX_LOG_BYTES = 16 * 1024 ** 2
MAX_LINE_BYTES = 65536
MAX_EVENTS = 2048
TIMESTAMP = re.compile(r'^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:\d\d))')
SYMBOLS = {'SyncFileIO::execute', 'os_aio_windows_handler', 'os_aio_handler', 'fil_aio_wait',
           'io_handler_thread', 'my_abort', 'ut_dbg_assertion_failed'}
FIX_COMMIT = 'c79224e38561f96aa1273f1e7e3cc357ad1b829e'


def instant(value):
    if not isinstance(value, str):
        raise ValueError('Fault audit times must be strings with an explicit offset')
    normalized = re.sub(r'\.(\d+)(?=Z$|[+-]\d\d:\d\d$)',
                        lambda match: '.' + match[1][:6].ljust(6, '0'), value)
    result = dt.datetime.fromisoformat(normalized.replace('Z', '+00:00'))
    if result.tzinfo is None:
        raise ValueError('Fault audit times require an explicit UTC offset')
    return result.astimezone(dt.timezone.utc)


def regular_file(path, root, maximum):
    path, root = path.absolute(), root.absolute()
    if not path.is_relative_to(root) or any(part in ('.', '..') for part in path.parts):
        raise ValueError('Fault evidence must remain within the explicitly selected root')
    for current in [*reversed(path.parents), path]:
        info = current.lstat()
        if stat.S_ISLNK(info.st_mode) or getattr(info, 'st_file_attributes', 0) & getattr(stat, 'FILE_ATTRIBUTE_REPARSE_POINT', 0x400):
            raise ValueError('Fault evidence paths cannot be links or reparse points')
        if current != path and not stat.S_ISDIR(info.st_mode):
            raise ValueError('Fault evidence parents must be directories')
    if not stat.S_ISREG(info.st_mode) or info.st_size > maximum:
        raise ValueError('Fault evidence must be a bounded regular file')
    return info


def regular_directory(path):
    path = path.absolute()
    for current in [*reversed(path.parents), path]:
        info = current.lstat()
        if (not stat.S_ISDIR(info.st_mode) or stat.S_ISLNK(info.st_mode)
                or getattr(info, 'st_file_attributes', 0) & getattr(stat, 'FILE_ATTRIBUTE_REPARSE_POINT', 0x400)):
            raise ValueError('Fault evidence roots must be non-linked directories')
    return path


def marker(raw, number, context):
    text = raw.decode('utf-8', errors='replace')
    matched = TIMESTAMP.match(text)
    own_time = instant(matched[1]) if matched else None
    context = own_time or context
    if context is None:
        return None, context
    result = {'line': number, 'lineSha256': hashlib.sha256(raw).hexdigest()}
    result['timeUtc' if own_time else 'contextTimeUtc'] = context.isoformat()
    code = re.search(r'\[(MY-\d{6})\]', text)
    if code:
        result['code'] = code[1]
    error = re.search(r'Operating system error number (\d+) in a file operation', text)
    assertion = re.search(r'Assertion failure:\s*os0file\.cc:(\d+)', text)
    process = re.search(r'starting as process\s+(\d+)', text)
    symbol = re.search(r'mysqld\.exe!([A-Za-z_][A-Za-z0-9_:]*)', text)
    if own_time and error and result.get('code') == 'MY-012611':
        result.update(kind='os-error', errorNumber=int(error[1]))
    elif own_time and assertion and result.get('code') == 'MY-013183':
        result.update(kind='assertion', sourceFile='os0file.cc', sourceLine=int(assertion[1]))
    elif own_time and process and result.get('code') == 'MY-010116':
        result.update(kind='server-start', processId=int(process[1]))
    elif own_time and result.get('code') == 'MY-010931':
        result.update(kind='server-ready')
    elif own_time and result.get('code') in ('MY-013105', 'MY-010910'):
        result.update(kind='shutdown-request' if result['code'] == 'MY-013105' else 'shutdown-complete')
    elif symbol and symbol[1] in SYMBOLS:
        result.update(kind='backtrace', symbol=symbol[1])
    else:
        return None, context
    return result, context


def audit_log(path, root, start, end):
    if path.suffix.casefold() != '.err':
        raise ValueError('Only explicitly selected MySQL error logs may be read')
    before = regular_file(path, root, MAX_LOG_BYTES)
    digest, context = hashlib.sha256(), None
    events, historical = [], collections.Counter()
    descriptor = os.open(path, os.O_RDONLY | getattr(os, 'O_NOFOLLOW', 0)
                         | getattr(os, 'O_BINARY', 0) | getattr(os, 'O_NONBLOCK', 0))
    scanned, number = 0, 0
    with os.fdopen(descriptor, 'rb') as stream:
        opened = os.fstat(stream.fileno())
        if not stat.S_ISREG(opened.st_mode) or opened.st_ino != before.st_ino:
            raise ValueError('Error log changed before the bounded snapshot read')
        while scanned < before.st_size:
            raw = stream.readline(min(MAX_LINE_BYTES + 1, before.st_size - scanned))
            if not raw:
                raise ValueError('Error log was truncated during its bounded snapshot read')
            if len(raw) > MAX_LINE_BYTES:
                raise ValueError('Error log line exceeded the fixed audit budget')
            scanned += len(raw)
            number += 1
            digest.update(raw)
            selected, context = marker(raw, number, context)
            if selected is None:
                continue
            if selected['kind'] in ('os-error', 'assertion'):
                label = ('os-error-' + str(selected['errorNumber']) if selected['kind'] == 'os-error'
                         else 'assertion-os0file-' + str(selected['sourceLine']))
                historical[label] += 1
            if start <= context <= end:
                events.append(selected)
                if len(events) > MAX_EVENTS:
                    raise ValueError('Fault markers exceeded the bounded event budget')
        after = os.fstat(stream.fileno())
    if (after.st_ino != opened.st_ino or after.st_size < before.st_size
            or after.st_size == before.st_size and after.st_mtime_ns != before.st_mtime_ns):
        raise ValueError('Error log identity or fixed snapshot changed during reading')
    return {'path': str(path.absolute()), 'snapshotBytes': scanned, 'snapshotSha256': digest.hexdigest(),
            'appendedDuringRead': after.st_size > before.st_size, 'events': events,
            'historicalMarkerCounts': dict(historical)}


def source_facts(root):
    paths = {'old': root / 'storage_innobase_os_os0file.cc', 'fixed': root / 'mysql-8.0.29-os0file.cc',
             'commit': root / 'bug-30567295-official-commit.json'}
    contents = {}
    for kind, path in paths.items():
        regular_file(path, root, 2 * 1024 ** 2)
        contents[kind] = path.read_bytes()
    old, fixed = contents['old'].decode('utf-8'), contents['fixed'].decode('utf-8')
    signature = 'ssize_t SyncFileIO::execute(Slot *slot)'
    start = old.find(signature)
    end = old.find('\n}', start)
    body = old[start:end + 2] if start >= 0 and end >= 0 else ''
    guard = 'ut_a(ret || GetLastError() != ERROR_IO_PENDING);'
    guard_offset = body.find(guard)
    call = old.find('ssize_t n_bytes = SyncFileIO::execute(slot);')
    wait = old.find('if (n_bytes < 0 && GetLastError() == ERROR_IO_PENDING)', call)
    commit = json.loads(contents['commit'])
    return {'snapshotSha256': {name: hashlib.sha256(value).hexdigest() for name, value in contents.items()},
            'oldPendingGuardPresent': bool(body) and guard_offset >= 0,
            'oldPendingGuardLine': old[:start + guard_offset].count('\n') + 1 if guard_offset >= 0 else None,
            'oldRetryCallsGuardBeforePendingWait': call >= 0 and wait > call,
            'oldCancelledErrorRetried': 'case OS_FILE_OPERATION_ABORTED:' in old
                                      and 'std::chrono::milliseconds(100)' in old,
            'fixedSlotSyncHelperRemoved': signature not in fixed and 'SyncFileIO::execute(slot)' not in fixed,
            'fixedRetryQueuesReadAndWrite': 'Retry failed read/write async operation.' in fixed
                                           and '(!ret && GetLastError() == ERROR_IO_PENDING)' in fixed
                                           and 'err = DB_ERROR_UNSET;' in fixed,
            'officialFixCommit': commit.get('sha'),
            'officialCommitMatchesFailure': commit.get('sha') == FIX_COMMIT
                                            and '30567295' in commit.get('message', '')
                                            and 'triggering an assertion' in commit.get('message', '')}


def diagnose(logs, source, windows=None):
    events = [row for log in logs for row in log['events']]
    timed = [row for row in events if 'timeUtc' in row]
    faults = [row for row in timed if row['kind'] == 'os-error' and row['errorNumber'] == 995]
    assertions = [row for row in timed if row['kind'] == 'assertion' and row['sourceLine'] == 3776]
    stacks = {row['symbol'] for row in events if row['kind'] == 'backtrace'}
    ordered_faults = sorted(faults, key=lambda row: instant(row['timeUtc']))
    ordered_assertions = sorted(assertions, key=lambda row: instant(row['timeUtc']))
    first = ordered_faults[0] if ordered_faults else None
    starts = [row for row in timed if row['kind'] == 'server-start'
              and first is not None and instant(row['timeUtc']) <= instant(first['timeUtc'])]
    prior = max(starts, key=lambda row: instant(row['timeUtc'])) if starts else None
    no_shutdown = (prior is not None and not any(row['kind'].startswith('shutdown-')
                   and instant(prior['timeUtc']) < instant(row['timeUtc']) < instant(first['timeUtc']) for row in timed))
    facts = source or {}
    supported = (bool(faults) and bool(assertions) and {'SyncFileIO::execute', 'os_aio_windows_handler'} <= stacks
                 and facts.get('oldPendingGuardPresent') is True and facts.get('oldPendingGuardLine') == 3776
                 and facts.get('oldRetryCallsGuardBeforePendingWait') is True
                 and facts.get('oldCancelledErrorRetried') is True and facts.get('officialCommitMatchesFailure') is True)
    crash_pids = {row['processId'] for log in (windows or {}).get('logs', []) for row in log.get('events', [])
                  if row.get('kind') == 'mysql-crash' and row.get('provider') == 'Application Error' and row.get('id') == 1000
                  and row.get('ExceptionCode', '').casefold() == '80000003' and type(row.get('processId')) is int
                  and first is not None and 'timeUtc' in row
                  and 0 <= (instant(row['timeUtc']) - instant(first['timeUtc'])).total_seconds() <= 60}
    return {'os995Markers': len(faults), 'assertion3776Markers': len(assertions), 'stackSymbols': sorted(stacks),
            'firstOs995Utc': first['timeUtc'] if first else None,
            'firstAssertionUtc': ordered_assertions[0]['timeUtc'] if ordered_assertions else None,
            'precedingServerStart': {'timeUtc': prior['timeUtc'], 'processId': prior['processId']} if prior else None,
            'precedingProcessMatchesWindowsCrash': prior is not None and prior['processId'] in crash_pids,
            'noLoggedShutdownBetweenStartAndFault': no_shutdown,
            'knownEngineRetryAssertionPathSupported': supported, 'cancellationOriginEstablished': False,
            'engineFixDeployed': False,
            'limitations': ['The 995 cancellation and the 997 pending-result assertion are distinct stages',
                            'Windows 100 ns timestamps normalize to microseconds for time comparison, without rounding up',
                            'Backtraces without their own timestamp retain context time only',
                            'No logged shutdown or crash PID match does not identify a cancelling thread or application',
                            'An official source fix matches the fatal path but does not authorize an upgrade or prove original cancellation cause']}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--log-root', required=True, type=Path)
    parser.add_argument('--source-root', required=True, type=Path)
    parser.add_argument('--windows-receipt', type=Path)
    parser.add_argument('--start', required=True)
    parser.add_argument('--end', required=True)
    parser.add_argument('--output', required=True, type=Path)
    arguments = parser.parse_args()
    start, end = instant(arguments.start), instant(arguments.end)
    if not 0 < (end - start).total_seconds() <= 86400:
        raise ValueError('Use a positive fault window no longer than 24 hours')
    if arguments.output.exists() or arguments.output.absolute().is_relative_to(arguments.log_root.absolute()):
        raise ValueError('Use a new evidence output outside the MySQL log root')
    regular_directory(arguments.source_root)
    logs = sorted(regular_directory(arguments.log_root).glob('*.err'))
    if not 1 <= len(logs) <= 8:
        raise ValueError('Choose an explicit bounded MySQL error-log directory')
    reports = [audit_log(path, arguments.log_root, start, end) for path in logs]
    source = source_facts(arguments.source_root)
    windows = None
    if arguments.windows_receipt:
        regular_file(arguments.windows_receipt, arguments.windows_receipt.parent, 2 * 1024 ** 2)
        windows = json.loads(arguments.windows_receipt.read_text(encoding='utf-8-sig'))
        if instant(windows.get('startUtc', '')) != start or instant(windows.get('endUtc', '')) != end:
            raise ValueError('Windows receipt must use the same explicit fault window')
    result = {'collectedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'startUtc': start.isoformat(), 'endUtc': end.isoformat(),
              'productionChanged': False, 'logs': reports, 'source': source,
              'diagnosis': diagnose(reports, source, windows), 'toolSha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest()}
    arguments.output.parent.mkdir(parents=True, exist_ok=True)
    with arguments.output.open('x', encoding='utf-8') as stream:
        json.dump(result, stream, ensure_ascii=False, indent=2)
        stream.write('\n')
    print(json.dumps({'output': str(arguments.output.absolute()), 'diagnosis': result['diagnosis']}, ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
