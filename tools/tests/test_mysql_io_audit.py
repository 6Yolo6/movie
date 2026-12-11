import copy
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import stat
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

from tools.maintenance import mysql_io_audit as AUDIT


class MysqlIoAuditTest(unittest.TestCase):
    def window(self):
        return AUDIT.instant('2026-12-06T01:30:00Z'), AUDIT.instant('2026-12-06T02:30:00Z')

    def lines(self):
        return (b'2026-12-06T01:39:01.211631Z 0 [System] [MY-010116] [Server] mysqld starting as process 8008\n'
                b'2026-12-06T01:39:10.453931Z 0 [System] [MY-010931] [Server] ready for connections\n'
                b'2026-12-06T01:45:55.015542Z 0 [ERROR] [MY-012611] [InnoDB] Operating system error number 995 in a file operation.\n'
                b'2026-12-06T01:45:55.126861Z 0 [ERROR] [MY-013183] [InnoDB] Assertion failure: os0file.cc:3776\n'
                b'mysqld.exe!SyncFileIO::execute()\nmysqld.exe!os_aio_windows_handler()\n'
                b'Connection details: password=fixture-secret account=fixture-private SELECT private_table;\n')

    def logs(self, root):
        path = root / 'fixture.err'
        path.write_bytes(self.lines())
        return [AUDIT.audit_log(path, root, *self.window())]

    def source(self, root):
        guard = 'ut_a(ret || GetLastError() != ERROR_IO_PENDING);'
        old = ('\n' * 3774 + 'ssize_t SyncFileIO::execute(Slot *slot) {\n' + guard + '\n}\n'
               'ssize_t n_bytes = SyncFileIO::execute(slot);\n'
               'if (n_bytes < 0 && GetLastError() == ERROR_IO_PENDING) {}\n'
               'case OS_FILE_OPERATION_ABORTED:\nstd::chrono::milliseconds(100);\n')
        fixed = ('Retry failed read/write async operation.\n'
                 '(!ret && GetLastError() == ERROR_IO_PENDING)\nerr = DB_ERROR_UNSET;\n')
        (root / 'storage_innobase_os_os0file.cc').write_text(old, encoding='utf-8')
        (root / 'mysql-8.0.29-os0file.cc').write_text(fixed, encoding='utf-8')
        (root / 'bug-30567295-official-commit.json').write_text(json.dumps(
            {'sha': AUDIT.FIX_COMMIT, 'message': 'Bug #30567295: retry triggering an assertion'}), encoding='utf-8')
        return AUDIT.source_facts(root)

    def test_fault_times_require_offsets_and_normalize_equivalent_instants(self):
        self.assertEqual(AUDIT.instant('2026-12-06T09:45:55+08:00'), AUDIT.instant('2026-12-06T01:45:55Z'))
        self.assertEqual(AUDIT.instant('2026-12-06T01:45:55.1234567Z'), AUDIT.instant('2026-12-06T01:45:55.123456Z'))
        self.assertEqual(AUDIT.instant('2026-12-06T09:45:55.1234567+08:00'), AUDIT.instant('2026-12-06T01:45:55.123456Z'))
        self.assertEqual(AUDIT.instant('2026-12-06T01:45:55.1Z'), AUDIT.instant('2026-12-06T01:45:55.100000Z'))
        with self.assertRaises(ValueError):
            AUDIT.instant('2026-12-06T09:45:55')

    def test_log_snapshot_exports_typed_faults_not_sql_passwords_or_raw_messages(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            reports = self.logs(root)
        report = reports[0]
        self.assertEqual(len(self.lines()), report['snapshotBytes'])
        self.assertEqual(hashlib.sha256(self.lines()).hexdigest(), report['snapshotSha256'])
        self.assertFalse(report['appendedDuringRead'])
        self.assertEqual(6, len(report['events']))
        self.assertEqual({'os-error-995': 1, 'assertion-os0file-3776': 1}, report['historicalMarkerCounts'])
        encoded = json.dumps(report)
        for private in ('fixture-secret', 'fixture-private', 'private_table', 'Connection details'):
            self.assertNotIn(private, encoded)
        self.assertNotIn('timeUtc', report['events'][4])
        self.assertIn('contextTimeUtc', report['events'][4])

    def test_query_text_without_expected_mysql_code_is_not_a_fault_record(self):
        for text in ('2026-12-06T01:45:55Z SELECT "Operating system error number 995 in a file operation"\n',
                     '2026-12-06T01:45:55Z [MY-010001] Assertion failure: os0file.cc:3776\n',
                     '2026-12-06T01:45:55Z [MY-010001] Operating system error number 995 in a file operation\n'):
            with self.subTest(text=text):
                result, _ = AUDIT.marker(text.encode(), 1, None)
                self.assertIsNone(result)

    def test_snapshot_window_and_historical_markers_are_separate(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            path = root / 'fixture.err'
            path.write_bytes(self.lines() + b'2026-12-07T01:45:55Z [MY-012611] Operating system error number 995 in a file operation\n')
            report = AUDIT.audit_log(path, root, *self.window())
        self.assertEqual(2, report['historicalMarkerCounts']['os-error-995'])
        self.assertEqual(1, sum(row['kind'] == 'os-error' for row in report['events']))

    def test_live_append_does_not_change_the_frozen_prefix_hash_or_marker_count(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            path = root / 'fixture.err'
            path.write_bytes(self.lines())
            original = AUDIT.marker
            appended = [False]
            def append(raw, number, context):
                if not appended[0]:
                    with path.open('ab') as stream:
                        stream.write(b'2026-12-06T01:46:00Z [MY-012611] Operating system error number 995 in a file operation\n')
                    appended[0] = True
                return original(raw, number, context)
            with mock.patch.object(AUDIT, 'marker', new=append):
                report = AUDIT.audit_log(path, root, *self.window())
        self.assertTrue(report['appendedDuringRead'])
        self.assertEqual(hashlib.sha256(self.lines()).hexdigest(), report['snapshotSha256'])
        self.assertEqual(1, report['historicalMarkerCounts']['os-error-995'])

    def test_truncation_line_size_and_marker_budgets_fail_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            path = root / 'fixture.err'
            path.write_bytes(self.lines())
            original = AUDIT.marker
            def truncate(raw, number, context):
                path.write_bytes(b'')
                return original(raw, number, context)
            with mock.patch.object(AUDIT, 'marker', new=truncate), self.assertRaises(ValueError):
                AUDIT.audit_log(path, root, *self.window())
            path.write_bytes(b'x' * (AUDIT.MAX_LINE_BYTES + 1) + b'\n')
            with self.assertRaises(ValueError):
                AUDIT.audit_log(path, root, *self.window())
            path.write_bytes(self.lines())
            with mock.patch.object(AUDIT, 'MAX_EVENTS', 1), self.assertRaises(ValueError):
                AUDIT.audit_log(path, root, *self.window())
            with mock.patch.object(AUDIT, 'MAX_LOG_BYTES', 1), self.assertRaises(ValueError):
                AUDIT.audit_log(path, root, *self.window())

    def test_fault_files_cannot_escape_the_named_root_or_follow_reparse_parents(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            path = root / 'inside/fixture.err'
            with self.assertRaises(ValueError):
                AUDIT.regular_file(root.parent / 'outside.err', root, 1000)
            original = Path.lstat
            def reparse(current):
                if current == root / 'inside':
                    return SimpleNamespace(st_mode=stat.S_IFDIR, st_file_attributes=0x400)
                if current == path:
                    raise AssertionError('Do not query a child under a reparse directory')
                return original(current)
            with mock.patch.object(Path, 'lstat', new=reparse), self.assertRaises(ValueError):
                AUDIT.regular_file(path, root, 1000)

    @unittest.skipIf(os.name == 'nt', 'Actual symbolic links require Windows creation privileges')
    def test_actual_linked_log_and_root_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            original = root / 'original.err'
            original.write_bytes(self.lines())
            link = root / 'linked.err'
            link.symlink_to(original)
            with self.assertRaises(ValueError):
                AUDIT.audit_log(link, root, *self.window())
            linked_root = root / 'linked-root'
            linked_root.symlink_to(root, target_is_directory=True)
            with self.assertRaises(ValueError):
                AUDIT.regular_directory(linked_root)

    def test_source_mapping_keeps_995_cancellation_and_997_assertion_stages_distinct(self):
        with tempfile.TemporaryDirectory() as directory:
            facts = self.source(Path(directory).resolve())
        self.assertTrue(facts['oldPendingGuardPresent'])
        self.assertEqual(3776, facts['oldPendingGuardLine'])
        self.assertTrue(facts['oldRetryCallsGuardBeforePendingWait'])
        self.assertTrue(facts['fixedSlotSyncHelperRemoved'])
        self.assertTrue(facts['fixedRetryQueuesReadAndWrite'])
        self.assertTrue(facts['officialCommitMatchesFailure'])

    def test_known_engine_fatal_path_is_not_reported_as_the_cancellation_origin_or_deployment(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            logs, source = self.logs(root), self.source(root)
        windows = {'logs': [{'events': [{'kind': 'mysql-crash', 'provider': 'Application Error', 'id': 1000,
                                        'ExceptionCode': '80000003', 'processId': 8008,
                                        'timeUtc': '2026-12-06T01:45:58Z'}]}]}
        result = AUDIT.diagnose(logs, source, windows)
        self.assertTrue(result['knownEngineRetryAssertionPathSupported'])
        self.assertTrue(result['precedingProcessMatchesWindowsCrash'])
        self.assertTrue(result['noLoggedShutdownBetweenStartAndFault'])
        self.assertFalse(result['cancellationOriginEstablished'])
        self.assertFalse(result['engineFixDeployed'])
        for field, value in (('processId', 42), ('timeUtc', '2026-12-06T02:00:00Z'), ('ExceptionCode', 'other'), ('id', 42)):
            altered = copy.deepcopy(windows)
            altered['logs'][0]['events'][0][field] = value
            with self.subTest(field=field):
                self.assertFalse(AUDIT.diagnose(logs, source, altered)['precedingProcessMatchesWindowsCrash'])

    def test_missing_source_stack_or_assertion_does_not_claim_the_engine_path(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            logs, source = self.logs(root), self.source(root)
        for change in ('source', 'stack', 'line'):
            altered, facts = copy.deepcopy(logs), copy.deepcopy(source)
            if change == 'source':
                facts['officialCommitMatchesFailure'] = False
            elif change == 'stack':
                altered[0]['events'] = [row for row in altered[0]['events'] if row['kind'] != 'backtrace']
            else:
                for row in altered[0]['events']:
                    if row['kind'] == 'assertion':
                        row['sourceLine'] = 1
            with self.subTest(change=change):
                self.assertFalse(AUDIT.diagnose(altered, facts)['knownEngineRetryAssertionPathSupported'])

    def test_logged_shutdown_is_not_hidden_by_the_fatal_path_diagnosis(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            logs, source = self.logs(root), self.source(root)
        logs[0]['events'].append({'kind': 'shutdown-request', 'timeUtc': '2026-12-06T01:44:00Z'})
        self.assertFalse(AUDIT.diagnose(logs, source)['noLoggedShutdownBetweenStartAndFault'])


if __name__ == '__main__':
    unittest.main()
