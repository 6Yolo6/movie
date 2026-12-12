import copy
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'maintenance'))
import catalog_research_sql_contract as SQL


class ResearchSqlContractTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.output = self.root / 'evidence'
        self.run_id = '0123456789ab'
        self.mysql = 'a' * 64
        self.runner = 'b' * 64
        self.facts = {'id': self.mysql, 'labels': {'com.gying.fixture': SQL.KIND, 'com.gying.fixture.run': self.run_id},
                      'network': 'none', 'ports': {}, 'privileged': False, 'readonly': True, 'mounts': [],
                      'running': False, 'exit': 0, 'oom': False}

    def runner_facts(self, arm='candidate'):
        facts = copy.deepcopy(self.facts)
        facts.update(id=self.runner, network='container:' + self.mysql)
        mounts = {'/probe': ('probe', False), '/context.json': ('context.json', False),
                  '/results': ('run-' + arm, True)}
        if arm == 'candidate':
            mounts['/candidate'] = ('candidate', False)
        facts['mounts'] = [{'Type': 'bind', 'Source': str(self.output / source), 'Destination': destination, 'RW': writable}
                           for destination, (source, writable) in mounts.items()]
        return facts

    def inspect(self, facts, parent=None):
        def execute(arguments, **settings):
            if arguments[:2] != ['docker', 'inspect']:
                raise AssertionError('Unexpected Docker mutation')
            selected = parent if arguments[-1] == self.mysql and parent is not None else facts
            return json.dumps(selected).encode()
        return patch.object(SQL, 'execute', side_effect=execute)

    def test_network_none_mysql_and_exact_runner_mounts_are_accepted(self):
        with self.inspect(self.facts):
            SQL.own(self.mysql, self.run_id, self.output)
        for arm in ('baseline', 'candidate'):
            with self.inspect(self.runner_facts(arm), self.facts):
                SQL.own(self.runner, self.run_id, self.output, self.mysql, arm)

    def test_short_ids_and_wrong_roles_are_rejected_before_inspection(self):
        with patch.object(SQL, 'execute') as execute:
            for identifier, run_id, mysql, arm in [(self.mysql[:12], self.run_id, None, None),
                    (self.mysql, 'other-run', None, None), (self.runner, self.run_id, self.runner, 'candidate'),
                    (self.runner, self.run_id, self.mysql, 'unknown')]:
                with self.subTest(identifier=identifier, arm=arm), self.assertRaises(RuntimeError):
                    SQL.own(identifier, run_id, self.output, mysql, arm)
            execute.assert_not_called()

    def test_wrong_owner_or_public_mysql_network_refuses_cleanup(self):
        changes = [('id', self.runner), ('network', 'host'), ('network', 'bridge'),
                   ('ports', {'3306/tcp': [{'HostPort': '3306'}]}), ('privileged', True), ('readonly', False), ('labels', None),
                   ('labels', {'com.gying.fixture': SQL.KIND, 'com.gying.fixture.run': 'f' * 12})]
        for field, value in changes:
            facts = copy.deepcopy(self.facts)
            facts[field] = value
            with self.subTest(field=field, value=value), self.inspect(facts), self.assertRaises(RuntimeError):
                SQL.own(self.mysql, self.run_id, self.output)

    def test_runner_requires_this_marked_mysql_not_another_loopback(self):
        for network in ('none', 'bridge', 'host', 'container:' + 'c' * 64, 'container:' + self.runner):
            facts = self.runner_facts()
            facts['network'] = network
            with self.subTest(network=network), self.inspect(facts, self.facts), self.assertRaises(RuntimeError):
                SQL.own(self.runner, self.run_id, self.output, self.mysql, 'candidate')
        parent = copy.deepcopy(self.facts)
        parent['network'] = 'bridge'
        with self.inspect(self.runner_facts(), parent), self.assertRaises(RuntimeError):
            SQL.own(self.runner, self.run_id, self.output, self.mysql, 'candidate')

    def test_production_volume_or_writable_input_mount_is_rejected(self):
        for field, value in [('Type', 'volume'), ('Source', str(self.root / 'production')), ('RW', True), ('Destination', '/app/data')]:
            facts = self.runner_facts()
            facts['mounts'][0][field] = value
            with self.subTest(field=field), self.inspect(facts, self.facts), self.assertRaises(RuntimeError):
                SQL.own(self.runner, self.run_id, self.output, self.mysql, 'candidate')
        for action in ('duplicate', 'missing', 'extra'):
            facts = self.runner_facts()
            if action == 'duplicate':
                facts['mounts'][1] = copy.deepcopy(facts['mounts'][0])
            elif action == 'missing':
                facts['mounts'].pop()
            else:
                facts['mounts'].append({'Type': 'bind', 'Source': str(self.root), 'Destination': '/other', 'RW': True})
            with self.subTest(action=action), self.inspect(facts, self.facts), self.assertRaises(RuntimeError):
                SQL.own(self.runner, self.run_id, self.output, self.mysql, 'candidate')

    def test_desktop_translation_is_exact_and_linux_paths_remain_case_sensitive(self):
        self.assertEqual(SQL.bind_source('/run/desktop/mnt/host/e/fixture/data'), SQL.bind_source('E:\\fixture\\data'))
        self.assertNotEqual(SQL.bind_source('/run/desktop/mnt/host/e/production/data'), SQL.bind_source('E:\\fixture\\data'))
        self.assertNotEqual(SQL.bind_source('/fixture/Data'), SQL.bind_source('/fixture/data'))

    def test_output_is_new_external_and_cannot_overlap_inputs(self):
        repo, runtime = self.root / 'repo', self.root / 'runtime'
        self.assertEqual(self.output.resolve(), SQL.check_output(self.output, repo, (runtime,)))
        runtime.mkdir()
        for output in (repo / 'results', runtime / 'results', runtime, self.root):
            with self.subTest(output=output), self.assertRaises(ValueError):
                SQL.check_output(output, repo, (runtime,))

    def test_result_directories_never_collide_with_candidate_classes(self):
        directories = {self.output / 'candidate', self.output / 'probe', *(SQL.run_directory(self.output, arm) for arm in ('baseline', 'candidate'))}
        self.assertEqual(4, len(directories))
        with self.assertRaises(ValueError):
            SQL.run_directory(self.output, 'probe')

    def result(self):
        return {'sqlContractsPassed': True, 'checks': 30, 'digest': 'd' * 64, 'mysqlVersion': '8.0.46',
                'loadedClass': {'name': 'com.gying.movie.service.impl.CatalogResearchService',
                                'origin': 'file:/candidate/', 'sha256': 'c' * 64}}

    def test_loaded_sha_and_all_sql_checks_and_digest_are_required(self):
        SQL.check_contract(self.result(), 'c' * 64, True)
        for field, value in [('loadedClass', None), ('checks', 29), ('checks', True), ('checks', 30.0),
                ('sqlContractsPassed', False), ('digest', None), ('digest', 'short'), ('digest', 'g' * 64), ('mysqlVersion', ' ')]:
            result = self.result()
            result[field] = value
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                SQL.check_contract(result, 'c' * 64, True)
        with self.assertRaises(ValueError):
            SQL.check_contract(self.result(), 'e' * 64, True)
        with self.assertRaises(ValueError):
            SQL.check_contract(self.result(), 'c' * 64, False)

    def test_cleanup_refusal_records_failure_without_mutating_container(self):
        report = {'complete': True, 'cleanup': []}
        with patch.object(SQL, 'own', side_effect=RuntimeError('wrong owner')), patch.object(SQL, 'execute') as execute:
            SQL.cleanup_created([(self.runner, 'candidate')], self.run_id, self.output, self.mysql, report)
            execute.assert_not_called()
        self.assertFalse(report['complete'])
        self.assertFalse(report['cleanup'][0]['removed'])

    def test_cleanup_is_reverse_order_and_checks_actual_removal(self):
        report = {'complete': True, 'cleanup': []}
        with patch.object(SQL, 'own', return_value={'running': False}), patch.object(SQL, 'execute', return_value=b'') as execute:
            SQL.cleanup_created([(self.mysql, None), (self.runner, 'candidate')], self.run_id, self.output, self.mysql, report)
            removed = [call.args[0][-1] for call in execute.call_args_list if call.args[0][1] == 'rm']
        self.assertEqual([self.runner, self.mysql], removed)
        self.assertTrue(all(item['removed'] for item in report['cleanup']))
        with patch.object(SQL, 'own', return_value={'running': False}), patch.object(SQL, 'execute', return_value=self.runner.encode()):
            SQL.cleanup_created([(self.runner, 'candidate')], self.run_id, self.output, self.mysql, report)
        self.assertFalse(report['complete'])

    def test_failed_or_incomplete_cleanup_returns_nonzero_and_saves_summary(self):
        self.output.mkdir()
        for cleanup in ([], [{'removed': True}] * 2, [{'removed': True}, {'removed': True}, {'removed': False}]):
            report = {'complete': True, 'digestEqual': True, 'cleanup': cleanup}
            with self.subTest(cleanup=cleanup):
                self.assertEqual(1, SQL.finish_report(self.output, report))
                self.assertFalse(json.loads((self.output / 'summary.json').read_text())['complete'])
        report = {'complete': True, 'digestEqual': True, 'cleanup': [{'removed': True}] * 3}
        self.assertEqual(0, SQL.finish_report(self.output, report))


if __name__ == '__main__':
    unittest.main()
