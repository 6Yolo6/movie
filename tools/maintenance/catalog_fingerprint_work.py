"""Count snapshot fingerprint work with unchanged class bytes; plan by default, never a performance gate."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import uuid
import zipfile

from catalog_loaded_profile import PACKAGE, class_manifest, execute, library_manifest
from catalog_research_sql_contract import bind_source


KIND = 'catalog-fingerprint-work'
JAR = 'movie-backend-0.0.1-SNAPSHOT.jar'
MAIN = 'com/gying/movie/service/impl/CatalogResearchService.class'
HELPER = 'com/gying/movie/service/impl/CatalogSnapshotProfile$FrozenJdbc.class'
CASES = {'cold-first-page': 1, 'warm-documents': 32, 'warm-dense': 32, 'duplicate-dense': 32}
MEMO_CASES = {'cold-first-page': 1, 'warm-documents': 32, 'full-export': 92,
              'unchanged-refresh': 1, 'changed-refresh': 1, 'stale-dense': 1, 'concurrent-first-access': 8}


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def helper_manifest(root, expected):
    if (not isinstance(expected, dict) or not 2 <= len(expected) <= 16
            or 'CatalogSnapshotProfile.class' not in expected or Path(HELPER).name not in expected
            or any(not re.fullmatch(r'CatalogSnapshotProfile(?:\$[A-Za-z0-9_$]+)?\.class', name)
                   or not re.fullmatch('[0-9a-f]{64}', digest) for name, digest in expected.items())):
        raise ValueError('Use the original bare-name Snapshot helper manifest')
    selected = {path.name: sha(path) for path in (root / PACKAGE).glob('CatalogSnapshotProfile*.class')}
    if selected != expected:
        raise ValueError('The complete Snapshot helper family differs from its original protocol')
    return selected


def production():
    facts = json.loads(execute(['docker', 'inspect', '--format',
        '{"id":{{json .Id}},"image":{{json .Image}},"startedAt":{{json .State.StartedAt}}}', 'gying-movie-backend-1']))
    facts['jarSha256'] = execute(['docker', 'exec', facts['id'], 'sha256sum', '/app/' + JAR]).decode().split()[0]
    return facts


def validate_owned(facts, identifier, run_id, image, mounts):
    labels = facts.get('labels') or {}
    if (not re.fullmatch('[0-9a-f]{64}', identifier) or not re.fullmatch('[0-9a-f]{12}', run_id)
            or facts.get('id') != identifier or facts.get('image') != image
            or labels.get('com.gying.fixture') != KIND or labels.get('com.gying.fixture.run') != run_id
            or facts.get('user') != '10001:10001' or facts.get('memory') != 1024 ** 3
            or facts.get('swap') != 1024 ** 3 or facts.get('cpu') != 2 * 10 ** 9 or facts.get('network') != 'none'
            or facts.get('ports') or facts.get('privileged') is not False or facts.get('readonly') is not True
            or len(facts.get('mounts', [])) != len(mounts)):
        raise ValueError('Count-only fixture ownership or isolation differs')
    seen = set()
    for mount in facts['mounts']:
        destination = mount.get('Destination')
        expected = mounts.get(destination)
        if (expected is None or destination in seen or mount.get('Type') != 'bind'
                or bind_source(mount.get('Source', '')) != bind_source(expected[0]) or mount.get('RW') is not expected[1]):
            raise ValueError('Count-only fixture mount scope differs')
        seen.add(destination)
    return facts


def owned(identifier, run_id, image, mounts):
    template = '{"id":{{json .Id}},"image":{{json .Image}},"labels":{{json .Config.Labels}},"user":{{json .Config.User}},"memory":{{json .HostConfig.Memory}},"swap":{{json .HostConfig.MemorySwap}},"cpu":{{json .HostConfig.NanoCpus}},"network":{{json .HostConfig.NetworkMode}},"ports":{{json .HostConfig.PortBindings}},"privileged":{{json .HostConfig.Privileged}},"readonly":{{json .HostConfig.ReadonlyRootfs}},"mounts":{{json .Mounts}},"running":{{json .State.Running}},"exit":{{json .State.ExitCode}},"oom":{{json .State.OOMKilled}}}'
    return validate_owned(json.loads(execute(['docker', 'inspect', '--format', template, identifier])),
                          identifier, run_id, image, mounts)


def check_state(result, expected_class, origin, helper_sha, mode, source_queries):
    if (result.get('mode') != mode or result.get('rows') != 18324
            or result.get('repeats') != 32 or result.get('pageSize') != 200 or result.get('processors') != 2
            or result.get('maxHeapBytes') != 512 * 1024 ** 2 or result.get('countOnly') is not True
            or not isinstance(result.get('gcNames'), list)
            or sorted(result['gcNames']) != ['G1 Old Generation', 'G1 Young Generation']
            or result.get('providerRemoved') is not True or type(result.get('sourceQueries')) is not int or result['sourceQueries'] != source_queries
            or result.get('productionReady') is not False
            or result.get('loadedClass') != dict(name='com.gying.movie.service.impl.CatalogResearchService', origin=origin, sha256=expected_class)
            or result.get('frozenJdbcClass') != dict(name='com.gying.movie.service.impl.CatalogSnapshotProfile$FrozenJdbc',
                origin='file:/frozen-probe/', sha256=helper_sha)):
        raise ValueError('Complete unchanged-artifact count-only result is required')


def check_result(result, expected_class, origin, helper_sha):
    check_state(result, expected_class, origin, helper_sha, 'fingerprint-work-counts', 1)
    rows = result.get('cases', [])
    if len(rows) != len(CASES) or len({row.get('case') for row in rows}) != len(rows):
        raise ValueError('Count-only cases are missing or duplicated')
    for row in rows:
        if (row.get('case') not in CASES or type(row.get('calls')) is not int or row['calls'] != CASES[row['case']]
                or type(row.get('sha256Calls')) is not int or row['sha256Calls'] < 0
                or not isinstance(row.get('digest'), str) or not re.fullmatch('[0-9a-f]{64}', row['digest'])):
            raise ValueError('Count-only workload counters or response digest differ')
    if (not isinstance(result.get('firstPage'), dict) or result['firstPage'].get('total') != 18324
            or not isinstance(result['firstPage'].get('documents'), list) or len(result['firstPage']['documents']) != 200):
        raise ValueError('The complete first public page is required')


def check_memo_result(result, expected_class, origin, helper_sha, candidate):
    check_state(result, expected_class, origin, helper_sha, 'fingerprint-memo-contract', 3)
    for name in ('unchangedSnapshotReused', 'changedSnapshotReplaced', 'fingerprintChanged', 'oldDatasetReleased'):
        if result.get(name) is not True:
            raise ValueError('Memo snapshot/refresh ownership contract differs')
    if type(result.get('staleDenseRejected')) is not int or result['staleDenseRejected'] != 1:
        raise ValueError('Old fingerprint must be rejected after the new snapshot')
    for name in ('firstPageDigest', 'fullDocumentDigest', 'changedPageDigest'):
        if not isinstance(result.get(name), str) or not re.fullmatch('[0-9a-f]{64}', result[name]):
            raise ValueError('Complete memo response digest is required')
    for name in ('baselineHeapBytes', 'indexedHeapBytes', 'retainedCatalogBytes'):
        if type(result.get(name)) is not int or result[name] <= 0:
            raise ValueError('Positive retained heap observations are required')
    if result['indexedHeapBytes'] - result['baselineHeapBytes'] != result['retainedCatalogBytes']:
        raise ValueError('Retained heap must include full fingerprint cache population')
    expected_counts = dict(coldFirstPageHashes=200 if candidate else 18324, warmDocumentHashes=0,
                           fullExportHashes=18124 if candidate else 0,
                           unchangedRefreshHashes=0 if candidate else 18324,
                           changedRefreshHashes=200 if candidate else 18324)
    if any(type(result.get(name)) is not int or result[name] != value for name, value in expected_counts.items()):
        raise ValueError('Each current snapshot fingerprint must be computed only once')
    expected_sizes = dict(cacheSizeAfterFullExport=18324 if candidate else -1,
                          cacheSizeAfterUnchangedRefresh=18324 if candidate else -1,
                          cacheSizeAfterChangedRefresh=200 if candidate else -1)
    if any(result.get(name) != value for name, value in expected_sizes.items()):
        raise ValueError('Memo cache must be bounded and scoped to the current snapshot')
    concurrent = result.get('concurrent', {})
    if (concurrent.get('calls') != 8 or concurrent.get('responsesEqual') is not True
            or type(concurrent.get('sha256Calls')) is not int or concurrent['sha256Calls'] != (200 if candidate else 0)
            or concurrent.get('cacheSize') != (200 if candidate else -1)):
        raise ValueError('Concurrent first access must preserve responses and avoid duplicate hashing')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--runtime', type=Path, required=True)
    parser.add_argument('--libraries', type=Path, required=True)
    parser.add_argument('--frozen-profile', type=Path, required=True)
    parser.add_argument('--candidate-classes', type=Path, required=True)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--input-sha256', required=True)
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--profile', choices=('work', 'memo'), default='work')
    parser.add_argument('--run', action='store_true')
    args = parser.parse_args()
    repo = Path(execute(['git', 'rev-parse', '--show-toplevel']).decode().strip()).resolve()
    runtime, profile, classes, input_path, java = (path.resolve(strict=True) for path in
        (args.runtime, args.frozen_profile, args.candidate_classes, args.input, args.java))
    protocol = json.loads((profile / 'protocol.json').read_text(encoding='utf-8'))
    before = production()
    if (before['jarSha256'] != protocol['runtimeJarSha256'] or sha(runtime / JAR) != before['jarSha256']
            or before['image'] != protocol['production']['image'] or args.input_sha256 != protocol['inputSha256']
            or not re.fullmatch('[0-9a-f]{64}', args.input_sha256) or sha(input_path) != args.input_sha256):
        raise ValueError('Use the frozen current JAR and exact public input')
    libraries, expected_libraries = library_manifest(runtime, protocol['libraries'], args.libraries)
    frozen_probe = profile / 'probe'
    expected_helpers = protocol['profileClasses']
    helper_manifest(frozen_probe, expected_helpers)
    candidate = class_manifest(classes, 'CatalogResearchService')
    with zipfile.ZipFile(runtime / JAR) as archive:
        baseline_class = hashlib.sha256(archive.read(MAIN)).hexdigest()
    output = args.output.resolve()
    if (output.exists() or output.is_relative_to(repo) or any(output.is_relative_to(path) or path.is_relative_to(output)
            for path in (runtime, libraries, profile, classes, input_path, java))):
        raise ValueError('Use a new external output separate from all inputs')
    cases = MEMO_CASES if args.profile == 'memo' else CASES
    plan = dict(production=before, baselineClassSha256=baseline_class, candidateClasses=candidate,
                helperClasses=expected_helpers, inputSha256=args.input_sha256, cases=cases,
                profile=args.profile,
                countOnly=True, maximumContainers=2, sequential=True, memoryBytes=1024 ** 3, cpuCount=2,
                performanceGate=False, productionReady=False)
    print(json.dumps(dict(mode='run' if args.run else 'plan', cases=cases, countOnly=True,
                         maximumContainers=2, productionReady=False)), flush=True)
    if not args.run:
        return 0
    image = json.loads(execute(['docker', 'image', 'inspect', '--format',
        '{"id":{{json .Id}},"volumes":{{json (index .Config "Volumes")}}}', before['image']]))
    if image['id'] != before['image'] or image.get('volumes'):
        raise ValueError('The count-only image must not create persistent volumes')
    output.mkdir(parents=True)
    probe = output / 'probe'
    selected_helper = output / 'frozen-probe'
    for name, expected in expected_helpers.items():
        destination = selected_helper / PACKAGE / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(frozen_probe / PACKAGE / name, destination)
        if sha(destination) != expected:
            raise ValueError('Snapshot helper changed while freezing')
    selected_candidate = output / 'candidate-classes'
    for name, expected in candidate.items():
        destination = selected_candidate / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(classes / name, destination)
        if sha(destination) != expected:
            raise ValueError('Candidate changed while freezing')
    sources = [repo / 'tools/benchmarks/CatalogFingerprintWorkProfile.java']
    if args.profile == 'memo':
        sources.append(repo / 'tools/benchmarks/CatalogFingerprintMemoProfile.java')
    fingerprints = {str(source): sha(source) for source in sources}
    fingerprints[str(Path(__file__))] = sha(Path(__file__))
    for source in sources:
        shutil.copyfile(source, output / source.name)
    shutil.copyfile(__file__, output / Path(__file__).name)
    execute([str(java.with_name('javac.exe' if os.name == 'nt' else 'javac')), '-J-Xmx128m',
             '-J-XX:ActiveProcessorCount=2', '--release', '17', '-encoding', 'UTF-8', '-g', '-parameters',
             '-cp', os.pathsep.join((str(runtime / JAR), str(libraries / '*'), str(selected_helper))),
             '-d', str(probe), *(str(output / source.name) for source in sources)])
    (output / 'plan.json').write_text(json.dumps(plan, indent=2) + '\n', encoding='utf-8')
    report = dict(plan=plan, runs=[], cleanup=[], complete=False, productionReady=False)
    for arm in ('baseline', 'candidate'):
        if production() != before:
            raise ValueError('Production changed before a count-only arm')
        destination = output / arm
        destination.mkdir()
        run_id = uuid.uuid4().hex[:12]
        mounts = {'/probe': (probe, False), '/frozen-probe': (selected_helper, False),
                  '/input.json': (input_path, False), '/results': (destination, True)}
        if arm == 'candidate':
            mounts['/candidate'] = selected_candidate, False
        expected = candidate[MAIN] if arm == 'candidate' else baseline_class
        origin = 'file:/candidate/' if arm == 'candidate' else 'file:/app/' + JAR
        command = ['docker', 'create', '--pull', 'never', '--network', 'none', '--read-only', '--cap-drop', 'ALL',
                   '--security-opt', 'no-new-privileges', '--user', '10001:10001', '--memory', '1g', '--memory-swap', '1g',
                   '--cpus', '2', '--pids-limit', '128', '--label', 'com.gying.fixture=' + KIND,
                   '--label', 'com.gying.fixture.run=' + run_id, '--tmpfs', '/tmp:rw,nosuid,size=64m,mode=1777']
        for target, (location, writable) in mounts.items():
            command += ['--mount', 'type=bind,source=' + str(location) + ',target=' + target + ('' if writable else ',readonly')]
        command += ['--entrypoint', 'java', before['image'], '-Xms128m', '-Xmx512m', '-XX:+UseG1GC', '-XX:ActiveProcessorCount=2',
                    '-Dfile.encoding=UTF-8', '-cp', '/probe:/frozen-probe:' + ('/candidate:' if arm == 'candidate' else '')
                    + '/app/' + JAR + ':/app/lib/*', 'com.gying.movie.service.impl.'
                    + ('CatalogFingerprintMemoProfile' if args.profile == 'memo' else 'CatalogFingerprintWorkProfile'),
                    expected, origin, expected_helpers[Path(HELPER).name], '/input.json', args.input_sha256,
                    '/results/result.json', '32', '200']
        identifier = execute(command).decode().strip()
        try:
            owned(identifier, run_id, before['image'], mounts)
            process = subprocess.run(['docker', 'start', '--attach', identifier], capture_output=True, timeout=180)
            (destination / 'java.log').write_bytes(process.stdout + process.stderr)
            facts = owned(identifier, run_id, before['image'], mounts)
            if facts['running'] or facts['exit'] != 0 or facts['oom']:
                raise ValueError('The count-only probe failed; preserve its isolated log')
            result = json.loads((destination / 'result.json').read_text(encoding='utf-8'))
            if args.profile == 'memo':
                check_memo_result(result, expected, origin, expected_helpers[Path(HELPER).name], arm == 'candidate')
            else:
                check_result(result, expected, origin, expected_helpers[Path(HELPER).name])
            report['runs'].append(dict(arm=arm, result=result))
            print(json.dumps(dict(arm=arm, result={name: value for name, value in result.items() if name != 'firstPage'})), flush=True)
        finally:
            facts = owned(identifier, run_id, before['image'], mounts)
            if facts['running']:
                execute(['docker', 'stop', '--time', '10', identifier], timeout=30)
            execute(['docker', 'rm', identifier])
            removed = not execute(['docker', 'ps', '-aq', '--no-trunc', '--filter', 'id=' + identifier]).strip()
            report['cleanup'].append(dict(id=identifier, removed=removed))
            (output / 'summary.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    old, new = (row['result'] for row in report['runs'])
    if args.profile == 'memo':
        report['responsesEqual'] = all(old[name] == new[name] for name in ('firstPageDigest', 'fullDocumentDigest', 'changedPageDigest'))
    else:
        report['responsesEqual'] = (old['firstPage'] == new['firstPage']
            and {row['case']: row['digest'] for row in old['cases']} == {row['case']: row['digest'] for row in new['cases']})
    report['inputsUnchanged'] = (production() == before and sha(runtime / JAR) == before['jarSha256']
        and class_manifest(classes, 'CatalogResearchService') == candidate and sha(input_path) == args.input_sha256
        and library_manifest(runtime, expected_libraries, libraries)[1] == expected_libraries
        and all(sha(Path(name)) == expected for name, expected in fingerprints.items())
        and helper_manifest(frozen_probe, expected_helpers) == expected_helpers
        and helper_manifest(selected_helper, expected_helpers) == expected_helpers
        and class_manifest(selected_candidate, 'CatalogResearchService') == candidate)
    report['complete'] = (report['responsesEqual'] and report['inputsUnchanged'] and len(report['cleanup']) == 2
                          and all(row['removed'] for row in report['cleanup']))
    (output / 'summary.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(dict(summary=str(output / 'summary.json'), complete=report['complete'],
                         responsesEqual=report['responsesEqual'], productionReady=False)), flush=True)
    return 0 if report['complete'] else 1


if __name__ == '__main__':
    sys.exit(main())
