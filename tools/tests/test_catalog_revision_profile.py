"""Pure protocol tests; no Docker, production data, credentials or database."""
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


SPEC = importlib.util.spec_from_file_location('catalog_revision_profile', Path(__file__).resolve().parents[1] / 'maintenance/catalog_revision_profile.py')
PROFILE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PROFILE)


def arm(cpu=10.0, latency=10.0):
    return {'cases': {case: {'cpuMillisPerSuccess': cpu, 'p95Millis': latency} for case in PROFILE.WORKER.CASES},
            'before': {'sourceDigest': 'same-source', 'resourceDigest': 'same-resource'},
            'after': {'sourceDigest': 'same-source', 'resourceDigest': 'same-resource'}}


class CatalogRevisionProtocolTest(unittest.TestCase):
    def test_reads_account_for_actual_30_and_60_second_consumer_ttls(self):
        self.assertEqual({'movieWatermarks': 2, 'resourceWatermarks': 0, 'revisionChecks': 2},
                         PROFILE.WORKER.READ_CASES['search-only-minute'])
        self.assertEqual({'movieWatermarks': 1, 'resourceWatermarks': 1, 'revisionChecks': 1},
                         PROFILE.WORKER.READ_CASES['ai-only-minute'])
        self.assertEqual({'movieWatermarks': 1, 'resourceWatermarks': 1, 'revisionChecks': 1},
                         PROFILE.WORKER.READ_CASES['research-only-minute'])
        self.assertEqual({'movieWatermarks': 4, 'resourceWatermarks': 2, 'revisionChecks': 2},
                         PROFILE.WORKER.READ_CASES['all-active-minute'])

    def test_read_benefit_cannot_hide_a_worse_usage_profile(self):
        before, after = arm(), arm(cpu=5)
        after['cases']['search-only-minute']['cpuMillisPerSuccess'] = 9
        result = PROFILE.compare(before, after)
        self.assertFalse(result['readScreenPassed'])
        self.assertTrue(result['sourceDigestsEqual'])

    def test_write_tail_failure_is_not_offset_by_read_savings(self):
        before, after = arm(), arm(cpu=5)
        after['cases']['resource-update']['p95Millis'] = 12.1
        result = PROFILE.compare(before, after)
        self.assertTrue(result['readScreenPassed'])
        self.assertFalse(result['writeLatencyScreenPassed'])

    def test_exact_twenty_percent_boundary_is_not_rejected_by_display_rounding(self):
        self.assertTrue(PROFILE.compare(arm(cpu=10), arm(cpu=8))['readScreenPassed'])

    def test_both_initial_and_changed_source_digests_must_match(self):
        before, after = arm(), arm(cpu=5)
        for when, key in [('before', 'sourceDigest'), ('after', 'resourceDigest')]:
            with self.subTest(when=when, key=key):
                changed = arm(cpu=5)
                changed[when][key] = 'different'
                self.assertFalse(PROFILE.compare(before, changed)['sourceDigestsEqual'])

    def test_break_even_counts_rows_not_insert_delete_transactions(self):
        before, after = arm(cpu=10), arm(cpu=5)
        after['cases']['movie-insert-delete']['cpuMillisPerSuccess'] = 14
        result = PROFILE.compare(before, after)
        self.assertEqual(2, result['worstExtraCpuMillisPerWrittenRow'])
        self.assertEqual(2.5, result['writeOnlyBreakEvenWrittenRowsPerActiveMinute']['all-active-minute'])

    def test_ai_only_candidate_performs_one_shared_check_per_minute(self):
        self.assertEqual(1, PROFILE.WORKER.READ_CASES['ai-only-minute']['revisionChecks'])
        self.assertEqual(1, PROFILE.WORKER.READ_CASES['research-only-minute']['revisionChecks'])
        self.assertEqual(2, PROFILE.WORKER.READ_CASES['ai-research-minute']['revisionChecks'])

    def test_full_refresh_cost_cannot_be_omitted_from_a_net_benefit_claim(self):
        result = PROFILE.compare(arm(cpu=10), arm(cpu=5))
        self.assertEqual(1, result['additionalFullRefreshesPerActiveMinuteUpperBound']['all-active-minute'])
        self.assertFalse(result['netCostProven'])
        self.assertTrue(result['netCostLimitations'])

    def test_sql_delimiter_is_preserved_without_naive_semicolon_splitting(self):
        with tempfile.TemporaryDirectory() as directory:
            sql = Path(directory) / 'trigger.sql'
            sql.write_text('DELIMITER $$\nCREATE TRIGGER fixture AFTER UPDATE ON fixture_table FOR EACH ROW BEGIN SELECT 1; SELECT 2; END$$\nDELIMITER ;\n', encoding='utf-8')
            self.assertEqual(['CREATE TRIGGER fixture AFTER UPDATE ON fixture_table FOR EACH ROW BEGIN SELECT 1; SELECT 2; END'],
                             PROFILE.WORKER.statements(sql))

    def test_unmarked_or_malformed_fixture_is_rejected_before_importing_database_driver(self):
        for run_id in ('production', 'a' * 11, 'a' * 13):
            with self.subTest(run_id=run_id):
                with self.assertRaises(ValueError):
                    PROFILE.WORKER.connect(run_id)

    def test_mysql_cpu_reads_the_correct_process_fields_and_rejects_wrong_pid_namespace(self):
        fields = ['0'] * 20
        fields[0], fields[11], fields[12] = 'S', '123', '45'
        with patch.object(PROFILE.WORKER.Path, 'read_text', return_value='1 (mysqld) ' + ' '.join(fields)), \
                patch.object(PROFILE.WORKER.os, 'sysconf', return_value=100, create=True):
            self.assertEqual(1680, PROFILE.WORKER.mysql_cpu_millis())
        for text in ('1 (python) ' + ' '.join(fields), '2 (mysqld) ' + ' '.join(fields)):
            with patch.object(PROFILE.WORKER.Path, 'read_text', return_value=text):
                with self.assertRaises(ValueError):
                    PROFILE.WORKER.mysql_cpu_millis()

    def test_measurement_rejects_unknown_or_unbounded_cases(self):
        for case, count in [('arbitrary-sql', 10), ('movie-update', 1001), ('movie-update', True), ('movie-update', 0)]:
            with self.subTest(case=case, count=count):
                with self.assertRaises(ValueError):
                    PROFILE.WORKER.measure(None, 'legacy', case, count)


if __name__ == '__main__':
    unittest.main()
