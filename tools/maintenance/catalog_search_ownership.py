"""Bounded single-consumer catalog ownership screening on the actual JRE; plan by default."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import subprocess
import uuid


KIND = 'catalog-search-ownership'
PACKAGE = Path('com/gying/movie/service/impl')


def execute(arguments, timeout=120):
    result = subprocess.run(arguments, capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError('Ownership command failed: ' + arguments[0] + '; exit=' + str(result.returncode))
    return result.stdout


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def identity():
    template = '{"id":{{json .Id}},"image":{{json .Image}},"startedAt":{{json .State.StartedAt}},"memory":{{json .HostConfig.Memory}}}'
    return json.loads(execute(['docker', 'inspect', '--format', template, 'gying-movie-backend-1']))


def inspect_owned(identifier, run_id):
    template = '{"id":{{json .Id}},"labels":{{json .Config.Labels}},"network":{{json .HostConfig.NetworkMode}},"memory":{{json .HostConfig.Memory}},"cpu":{{json .HostConfig.NanoCpus}},"ports":{{json .HostConfig.PortBindings}},"privileged":{{json .HostConfig.Privileged}},"mounts":{{json .Mounts}},"status":{{json .State.Status}},"exit":{{json .State.ExitCode}},"oom":{{json .State.OOMKilled}}}'
    facts = json.loads(execute(['docker', 'inspect', '--format', template, identifier]))
    if (not re.fullmatch('[0-9a-f]{64}', identifier) or facts['id'] != identifier
            or facts['labels'].get('com.gying.fixture') != KIND or facts['labels'].get('com.gying.fixture.run') != run_id
            or facts['network'] != 'none' or facts['ports'] or facts['privileged']
            or facts['memory'] != 1024 ** 3 or facts['cpu'] != 2 * 10 ** 9
            or any(mount['Type'] != 'bind' for mount in facts['mounts'])):
        raise RuntimeError('Fixture identity/isolation differs; refusing cleanup')
    return facts


def compare_pair(pair, old, new, usage='search'):
    if usage not in ('search', 'ai', 'research'):
        raise ValueError('Unknown single consumer')
    for result, expected_mode in ((old, usage + '-legacy'), (new, usage + '-shared')):
        shared = result.get('mode') == usage + '-shared'
        expected_views = {'aiOwnsSnapshot': not shared and usage == 'ai',
                          'researchOwnsSnapshot': not shared and usage == 'research',
                          'aiViewMaterialized': shared and usage == 'ai',
                          'researchViewMaterialized': shared and usage == 'research',
                          'documentsMaterialized': shared and usage == 'research'}
        if (result.get('mode') != expected_mode or result.get('rows') != 18324
                or result.get('processors') != 2 or result.get('maxHeapBytes') != 512 * 1024 ** 2
                or result.get('sourceQueries') != 1
                or any(result.get(key) is not value for key, value in expected_views.items())
                or not isinstance(result.get('digest'), str) or not re.fullmatch('[0-9a-f]{64}', result['digest'])):
            raise ValueError('Search workload, resource settings or lazy consumer ownership differs')
        for key in ('retainedCatalogBytes', 'initializeAllocatedBytes'):
            value = result.get(key)
            if type(value) not in (int, float) or not math.isfinite(value) or value <= 0:
                raise ValueError('Positive finite ownership measurements are required')
    if old.get('java') != new.get('java'):
        raise ValueError('The paired JREs differ')
    return {'pair': pair, 'digestEqual': old['digest'] == new['digest'],
            'retainedRatio': new['retainedCatalogBytes'] / old['retainedCatalogBytes'],
            'allocationRatio': new['initializeAllocatedBytes'] / old['initializeAllocatedBytes'],
            'consumerViewsLazy': new.get('sharedLoaded') is (usage != 'search')}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', required=True, type=Path)
    parser.add_argument('--input-sha256', required=True)
    parser.add_argument('--runtime', required=True, type=Path)
    parser.add_argument('--libraries', type=Path)
    parser.add_argument('--candidate-classes', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--java', required=True, type=Path)
    parser.add_argument('--usage', choices=('search', 'ai', 'research'), default='search')
    parser.add_argument('--adapter-source-ref', help='Explicit Git commit for the M0-C consumer adapters; required for AI/Research')
    parser.add_argument('--run', action='store_true')
    args = parser.parse_args()
    repo = Path(execute(['git', 'rev-parse', '--show-toplevel']).decode().strip()).resolve()
    frozen, runtime, candidate, java = (path.resolve(strict=True) for path in (args.input, args.runtime, args.candidate_classes, args.java))
    libraries = (args.libraries or runtime / 'lib').resolve(strict=True)
    source = repo / 'tools/benchmarks/CatalogSnapshotProfile.java'
    adapters = {}
    adapter_commit = None
    if args.adapter_source_ref:
        if not re.fullmatch(r'[A-Za-z0-9_./-]{1,80}', args.adapter_source_ref) or args.adapter_source_ref.startswith('-'):
            raise ValueError('Use a bounded explicit Git commit reference')
        adapter_commit = execute(['git', 'rev-parse', args.adapter_source_ref + '^{commit}']).decode().strip()
        if not re.fullmatch('[0-9a-f]{40}', adapter_commit):
            raise ValueError('A complete adapter source commit is required')
        for name in ('CatalogAiService', 'CatalogResearchService', 'CatalogTextIndex'):
            relative = 'backend/src/main/java/' + PACKAGE.as_posix() + '/' + name + '.java'
            content = execute(['git', 'show', adapter_commit + ':' + relative])
            if not 1 <= len(content) <= 128 * 1024:
                raise ValueError('Use bounded M0-C adapter sources')
            adapters[name + '.java'] = content
    if args.usage != 'search' and not adapters:
        raise ValueError('AI/Research ownership requires the reviewed M0-C consumer adapters')
    skinny = runtime / 'movie-backend-0.0.1-SNAPSHOT.jar'
    if (not re.fullmatch('[0-9a-f]{64}', args.input_sha256) or digest(frozen) != args.input_sha256
            or frozen.stat().st_size > 64 * 1024 ** 2 or not skinny.is_file()
            or not list(libraries.glob('spring-jdbc-*.jar'))):
        raise ValueError('Frozen public data and an existing bounded runtime are required')
    classes = sorted(path for path in (candidate / PACKAGE).glob('*.class')
                     if any(path.name == prefix + '.class' or path.name.startswith(prefix + '$')
                            for prefix in ('CatalogSnapshotService', 'CatalogRevisionReader', 'CatalogSearchIndexService')))
    if (not 3 <= len(classes) <= 24
            or not {'CatalogSnapshotService.class', 'CatalogRevisionReader.class', 'CatalogSearchIndexService.class'}
            .issubset(path.name for path in classes)):
        raise ValueError('Use the reviewed compiled snapshot/revision class families')
    production = identity()
    live_hash = execute(['docker', 'exec', production['id'], 'sha256sum', '/app/movie-backend-0.0.1-SNAPSHOT.jar']).decode().split()[0]
    if digest(skinny) != live_hash:
        raise ValueError('Runtime JAR differs from the actual backend')
    live_libraries = execute(['docker', 'exec', production['id'], 'sh', '-ec', 'sha256sum /app/lib/*.jar']).decode().splitlines()
    expected_libraries = {line.split()[1].rsplit('/', 1)[-1]: line.split()[0] for line in live_libraries}
    actual_libraries = {path.name: digest(path) for path in libraries.glob('*.jar')}
    if not 1 <= len(expected_libraries) <= 256 or expected_libraries != actual_libraries:
        raise ValueError('Compiler dependency libraries differ from the live backend')
    protocol = {'production': production, 'runtimeJarSha256': live_hash, 'catalogSha256': args.input_sha256,
                'sourceSha256': digest(source), 'driverSha256': digest(Path(__file__)), 'libraries': actual_libraries,
                'classes': {path.name: digest(path) for path in classes},
                'adapterSourceCommit': adapter_commit,
                'adapterSourceSha256': {name: hashlib.sha256(content).hexdigest() for name, content in adapters.items()},
                'order': [['legacy', 'shared'], ['shared', 'legacy'], ['legacy', 'shared']],
                'heapBytes': 512 * 1024 ** 2, 'containerBytes': 1024 ** 3, 'cpus': 2,
                'usage': args.usage,
                'cases': ['8 keyword results', 'filters for all/mv/tv/ac'] if args.usage == 'search'
                         else ['8 natural-search responses'] if args.usage == 'ai' else ['8 research-query responses'],
                'acceptance': 'per pair identical digest, only needed consumer initialized, retained objects and initialization allocation not above legacy by 5%',
                'limitations': ['Frozen JDBC excludes SQL, connections, row revision checks, network and real task peak',
                                'Offline forced GC is object retention evidence, not production RSS or an operational recommendation',
                                'Baseline uses live application classes; candidate includes the snapshot/revision/search families and explicitly frozen M0-C consumer adapters',
                                'A rejection is not offset by gains from forcing idle AI/Research consumers to warm up'],
                'productionReady': False}
    print(json.dumps({key: value for key, value in protocol.items() if key not in ('libraries', 'classes')}
                     | {'verifiedLibraryCount': len(actual_libraries), 'candidateClassCount': len(classes)},
                     ensure_ascii=False, indent=2), flush=True)
    if not args.run:
        return 0
    output = args.output.resolve()
    if output.exists() or output.is_relative_to(repo):
        raise ValueError('Use a new external evidence directory')
    output.mkdir(parents=True)
    (output / 'protocol.json').write_text(json.dumps(protocol, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    shutil.copyfile(source, output / source.name)
    shutil.copyfile(Path(__file__), output / Path(__file__).name)
    selected = output / 'candidate'
    for path in classes:
        destination = selected / PACKAGE / path.name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, destination)
    probe = output / 'probe'
    javac = java.with_name('javac.exe' if os.name == 'nt' else 'javac')
    if adapters:
        adapter_paths = []
        for name, content in adapters.items():
            path = output / 'adapter-source' / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)
            adapter_paths.append(str(path))
        execute([str(javac), '--release', '17', '-encoding', 'UTF-8', '-g', '-parameters', '-cp',
                 os.pathsep.join((str(selected), str(skinny), str(libraries / '*'))), '-d', str(selected), *adapter_paths])
        permitted = ('CatalogSnapshotService', 'CatalogRevisionReader', 'CatalogSearchIndexService',
                     'CatalogAiService', 'CatalogResearchService', 'CatalogTextIndex')
        compiled = list(selected.rglob('*.class'))
        if len(compiled) > 48 or any(path.parent != selected / PACKAGE
                or not any(path.name == prefix + '.class' or path.name.startswith(prefix + '$') for prefix in permitted)
                for path in compiled):
            raise ValueError('Unexpected adapter compilation output')
    protocol['frozenCandidateClasses'] = {path.relative_to(selected).as_posix(): digest(path) for path in selected.rglob('*.class')}
    (output / 'protocol.json').write_text(json.dumps(protocol, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    execute([str(javac), '--release', '17', '-encoding', 'UTF-8', '-cp', os.pathsep.join((str(selected), str(skinny), str(libraries / '*'))),
             '-d', str(probe), str(output / source.name)])
    report = {'productionChanged': None, 'productionReady': False, 'runs': [], 'pairs': [], 'cleanup': []}
    try:
        for pair, modes in enumerate(protocol['order'], 1):
            results = {}
            for mode in modes:
                run_id = uuid.uuid4().hex[:12]
                destination = output / (str(pair) + '-' + mode)
                destination.mkdir()
                command = ['docker', 'create', '--pull', 'never', '--network', 'none', '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
                           '--user', '10001:10001', '--memory', '1g', '--cpus', '2', '--pids-limit', '128', '--label', 'com.gying.fixture=' + KIND,
                           '--label', 'com.gying.fixture.run=' + run_id, '--tmpfs', '/tmp:rw,nosuid,size=64m,mode=1777',
                           '--mount', 'type=bind,source=' + str(probe) + ',target=/probe,readonly',
                           '--mount', 'type=bind,source=' + str(selected) + ',target=/candidate,readonly',
                           '--mount', 'type=bind,source=' + str(frozen) + ',target=/input.json,readonly',
                           '--mount', 'type=bind,source=' + str(destination) + ',target=/results', '--entrypoint', 'java', production['image'],
                           '-Xms128m', '-Xmx512m', '-XX:+UseG1GC', '-XX:ActiveProcessorCount=2', '-Dfile.encoding=UTF-8', '-cp',
                           '/probe:' + ('/candidate:' if mode == 'shared' else '') + '/app/movie-backend-0.0.1-SNAPSHOT.jar:/app/lib/*',
                           'com.gying.movie.service.impl.CatalogSnapshotProfile', args.usage + '-' + mode, '/input.json', '/results/result.json']
                identifier = execute(command).decode().strip()
                try:
                    inspect_owned(identifier, run_id)
                    logs = subprocess.run(['docker', 'start', '--attach', identifier], capture_output=True, timeout=240)
                    (destination / 'java.log').write_bytes(logs.stdout + logs.stderr)
                    facts = inspect_owned(identifier, run_id)
                    if facts['status'] != 'exited' or facts['exit'] != 0 or facts['oom']:
                        raise RuntimeError('Ownership probe failed; inspect java.log')
                    result = json.loads((destination / 'result.json').read_text(encoding='utf-8'))
                    result['pair'] = pair
                    report['runs'].append(result)
                    results[mode] = result
                    print(json.dumps({key: result[key] for key in ('pair', 'mode', 'rows', 'retainedCatalogBytes', 'initializeAllocatedBytes', 'digest')}, ensure_ascii=False), flush=True)
                finally:
                    facts = inspect_owned(identifier, run_id)
                    if facts['status'] == 'running':
                        execute(['docker', 'stop', '--time', '5', identifier], timeout=30)
                    execute(['docker', 'rm', identifier])
                    if execute(['docker', 'ps', '-aq', '--no-trunc', '--filter', 'id=' + identifier]).strip():
                        raise RuntimeError('Ownership fixture still exists after cleanup')
                    report['cleanup'].append({'id': identifier, 'removed': True})
            report['pairs'].append(compare_pair(pair, results['legacy'], results['shared'], args.usage))
        if (digest(source) != protocol['sourceSha256'] or digest(Path(__file__)) != protocol['driverSha256']
                or digest(frozen) != protocol['catalogSha256'] or digest(skinny) != live_hash
                or {path.name: digest(path) for path in libraries.glob('*.jar')} != actual_libraries
                or {path.relative_to(selected).as_posix(): digest(path) for path in selected.rglob('*.class')}
                   != protocol['frozenCandidateClasses']
                or any(digest(path) != protocol['classes'][path.name] for path in classes)):
            raise RuntimeError('Frozen source, input or classes changed')
        report['screenPassed'] = len(report['pairs']) == 3 and all(pair['digestEqual'] and pair['consumerViewsLazy']
                and pair['retainedRatio'] <= 1.05 and pair['allocationRatio'] <= 1.05 for pair in report['pairs'])
        report['decision'] = 'eligible-for-full-sql-review' if report['screenPassed'] else 'reject-full-catalog-for-' + args.usage + '-only'
    finally:
        report['productionChanged'] = identity() != production
        (output / 'summary.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if report['productionChanged']:
        raise RuntimeError('Production identity changed')
    print(json.dumps({'output': str(output / 'summary.json'), 'screenPassed': report['screenPassed'], 'decision': report['decision']}), flush=True)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
