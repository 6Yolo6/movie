import json
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'maintenance'))
import home_sql_work_profile as profile


def measurements():
    return [{'kind': kind, 'count': 20, 'rawMs': [30] * 20, 'medianMs': 30, 'p95Ms': 30,
             'mysqlCpuMs': 8 if kind == 'merged' else 10, 'workerCpuMs': 1}
            for order in profile.ORDER for kind in order]


def report_fixture():
    def actor(name, network):
        return {'id': name, 'network': network, 'ports': {}, 'mounts': [], 'privileged': False,
                'readonly': True, 'labels': {'com.gying.fixture.run': 'test'}}
    checks = [{'stage': stage, 'overall': total, 'rows': rows,
               'response': dict.fromkeys(profile.ORDER[0], profile.digest(str(total + rows).encode()))}
              for stage, total, rows in profile.STAGES]
    before = {'gying-movie-backend-1': {'image': 'backend'}}
    audit = {'sourceDigest': '1' * 64, 'resourceDigest': '2' * 64}
    conditions = {'version': '8.0.46'}
    report = {'run': 'test', 'complete': True, 'productionChanged': False, 'before': before, 'after': dict(before),
              'images': {'mysql': 'mysql', 'worker': 'worker'}, 'mysql': actor('mysql', 'none'),
              'worker': actor('worker', 'container:mysql'), 'beforeAudit': audit, 'afterAudit': dict(audit),
              'seed': {'movies': 18324, 'resources': 28347, 'guards': {'BEFORE': 4}, 'engine': conditions},
              'check': {'contracts': checks[:1], 'conditions': conditions},
              'boundaries': {'contracts': checks[1:-1], 'restored': checks[-1], 'conditions': conditions},
              'measure': {'reference': checks[0]['response']['baseline'], 'runs': measurements(), 'conditions': conditions},
              'cleanup': [{'id': role, 'removed': True} for role in ('worker', 'mysql')]}
    for step in ('seed', 'beforeAudit', 'check', 'boundaries', 'measure', 'afterAudit'):
        for suffix in ('Counters', 'Worker'):
            report[step + suffix] = {'memoryEvents': {'oom': 0, 'oom_kill': 0}}
    return report


class HomeSqlProfileTest(unittest.TestCase):
    images = {'backend': 'backend', 'mysql': 'mysql', 'worker': 'worker'}

    def test_cpu_and_latency_gate_applies_per_round_and_uses_raw_samples(self):
        self.assertEqual([.8] * 3, [pair['databaseCpuRatio'] for pair in profile.check_measurements(measurements())])
        for replacement in ({'count': 19}, {'rawMs': [30] * 19}, {'kind': 'top'}, {'p95Ms': 29},
                            {'rawMs': [float('nan')] + [30] * 19}, {'workerCpuMs': float('inf')},
                            {'mysqlCpuMs': 8.01}, {'rawMs': [33] * 20, 'medianMs': 33, 'p95Ms': 33}):
            with self.subTest(replacement=replacement), self.assertRaises(ValueError):
                runs = measurements()
                runs[3].update(replacement)
                profile.check_measurements(runs)
        with self.assertRaises(ValueError):
            profile.check_measurements(measurements()[:-1])

    def test_boundary_equality_and_rollback_are_required(self):
        profile.check_contracts(report_fixture())
        for change in (lambda report: report['boundaries']['contracts'].pop(),
                       lambda report: report['boundaries']['contracts'][1]['response'].update(merged='a' * 64),
                       lambda report: report['boundaries']['restored'].update(response=dict.fromkeys(profile.ORDER[0], 'f' * 64)),
                       lambda report: report['afterAudit'].update(resourceDigest='b' * 64)):
            report = report_fixture()
            change(report)
            with self.assertRaises(ValueError):
                profile.check_contracts(report)

    def test_fixture_rejects_incomplete_external_or_resource_changes(self):
        profile.check_fixture(report_fixture(), self.images)
        for change in (lambda report: report.update(complete=False), lambda report: report.update(productionChanged=True),
                       lambda report: report['cleanup'].pop(), lambda report: report['mysql'].update(network='bridge'),
                       lambda report: report['worker'].update(mounts=[{'RW': True}]),
                       lambda report: report['measureCounters']['memoryEvents'].update(oom=1),
                       lambda report: report['seed'].update(movies=18000)):
            report = report_fixture()
            change(report)
            with self.assertRaises(ValueError):
                profile.check_fixture(report, self.images)

    def test_bind_measurements_to_input_files_runtime_mapper_and_query(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            report = report_fixture()
            report['hashes'] = {'catalog.json': 'catalog'}
            report['mapperClasses'] = {}
            sql = {kind: 'WITH ' + kind for kind in profile.ORDER[0]}
            for name in profile.INPUTS:
                path = root / (name if name.endswith('.json') else 'source-' + name)
                content = json.dumps(sql).encode() if name == 'queries.json' else b'fixture'
                path.write_bytes(content)
                report['hashes'][name] = profile.digest(content)
            for kind in ('baseline', 'merged'):
                query = sql[kind].encode()
                mapper = b'\x01' + len(query).to_bytes(2, 'big') + query
                with zipfile.ZipFile(root / kind, 'w') as archive:
                    archive.writestr(profile.CLASS, mapper)
                report['mapperClasses'][kind] = profile.digest(mapper)
            report['runtimeJarSha256'] = profile.digest((root / 'baseline').read_bytes())
            def load():
                path = root / 'result.json'
                path.write_text(json.dumps(report), encoding='utf-8')
                return profile.load_screen(path, root / 'baseline', root / 'merged', 'catalog', self.images)
            self.assertTrue(load()['acceptance']['screenPassed'])
            for mapping, name in ((report, 'runtimeJarSha256'), (report['hashes'], 'fixture'),
                                  (report['hashes'], 'catalog.json'), (report['mapperClasses'], 'merged')):
                original = mapping[name]
                mapping[name] = '0' * 64
                with self.assertRaises(ValueError):
                    load()
                mapping[name] = original
            replaced = json.dumps(dict(sql, merged='WITH different')).encode()
            (root / 'queries.json').write_bytes(replaced)
            report['hashes']['queries.json'] = profile.digest(replaced)
            with self.assertRaisesRegex(ValueError, 'measured SQL'):
                load()

    def test_expected_recent_order_and_null_summary_come_from_the_seed(self):
        rows = [{'heat': index, 'id': str(index), 'summary': None if index == 8 else '内容'} for index in range(10)]
        recent = profile.recent_digest(iter(rows))
        self.assertEqual(recent, profile.recent_digest(reversed(rows)))
        rows[8]['summary'] = ''
        self.assertNotEqual(recent, profile.recent_digest(iter(rows)))
        rows[1]['heat'] = 2
        with self.assertRaises(ValueError):
            profile.recent_digest(iter(rows))

    def test_anonymous_cached_and_authorized_homepage_digests_must_match(self):
        signature = '1' * 64
        expected = '2' * 64
        common = {'cacheControl': 'no-store', 'bytes': 1, 'httpMs': 5, 'recentDigest': expected, 'digest': signature}
        miss = dict(common, phase='miss', queries=[{'ROWS_SENT': 90, 'TIMER_WAIT': 100}],
                    fetches={'movie_metadata': 100, 'resource_link': 90})
        hit = dict(common, phase='hit', queries=[], fetches={'movie_metadata': 0, 'resource_link': 0})
        row = {'homeProbes': {phase: {'requests': [miss, hit], 'minimumGapSeconds': 66}
                              for phase in ('cold', 'expired', 'restart')},
               'loads': [{'case': 'home', 'digest': profile.digest((signature * 10).encode())}]}
        self.assertEqual(profile.check_http([row], expected, 10)['queryCount'], 3)
        for change in (lambda value: value['homeProbes'].pop('cold'),
                       lambda value: value['homeProbes']['expired'].update(minimumGapSeconds=29),
                       lambda value: value['homeProbes']['restart']['requests'][0].update(queries=[]),
                       lambda value: value['homeProbes']['restart']['requests'][1].update(digest='0' * 64),
                       lambda value: value['homeProbes']['expired']['requests'][1]['fetches'].update(resource_link=1),
                       lambda value: value['homeProbes']['cold']['requests'][0].update(recentDigest='0' * 64),
                       lambda value: value['loads'][0].update(digest='0' * 64)):
            modified = json.loads(json.dumps(row))
            change(modified)
            with self.assertRaises(ValueError):
                profile.check_http([row, modified], expected, 10)
