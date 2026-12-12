"""Bounded catalog profiling with verified class origins; plan by default."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import uuid
import zipfile


PACKAGE = Path('com/gying/movie/service/impl')
KIND = 'catalog-loaded-profile'
ORIGIN = '/app/movie-backend-0.0.1-SNAPSHOT.jar'


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def execute(arguments, timeout=120):
    result = subprocess.run(arguments, capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError(f'Artifact profile command failed: {arguments[0]}; exit={result.returncode}')
    return result.stdout


def library_manifest(runtime, expected, override=None):
    directory = override if override is not None else runtime / 'lib'
    try:
        directory = directory.resolve(strict=True)
    except OSError as error:
        raise ValueError('Runtime dependency directory is missing') from error
    if not directory.is_dir():
        raise ValueError('Runtime dependency source must be a directory')
    libraries = {path.name: sha256(path) for path in directory.glob('*.jar')}
    if not 1 <= len(libraries) <= 256 or libraries != expected:
        raise ValueError('Runtime dependencies differ from production')
    return directory, libraries


def class_manifest(root, family):
    if family not in ('CatalogResearchService', 'CatalogTextIndex'):
        raise ValueError('Only the selected catalog class family may be overlaid')
    root = root.resolve(strict=True)
    directory = root / PACKAGE
    main = directory / (family + '.class')
    if not main.is_file():
        raise ValueError('Class root must contain com/gying/movie/service/impl/' + family + '.class')
    files = sorted(path for path in directory.glob('*.class')
                   if path.name == family + '.class' or path.name.startswith(family + '$'))
    if not 1 <= len(files) <= 12:
        raise ValueError('Use a bounded compiled class family')
    result = {}
    for path in files:
        data = path.read_bytes()
        if (path.is_symlink() or not path.resolve().is_relative_to(root) or not 8 <= len(data) <= 2 * 1024 ** 2
                or data[:4] != b'\xca\xfe\xba\xbe' or struct.unpack('>HH', data[4:8]) != (0, 61)):
            raise ValueError('Candidate must be a bounded Java 17 class within its root')
        result[path.relative_to(root).as_posix()] = hashlib.sha256(data).hexdigest()
    return result


def check_loaded(result, family, expected_hash, candidate):
    expected = {'name': 'com.gying.movie.service.impl.' + family,
                'sha256': expected_hash, 'origin': 'file:/candidate/' if candidate else 'file:' + ORIGIN}
    if result.get('loadedClass') != expected:
        raise ValueError('Loaded class origin/hash does not match the selected arm')


def check_result(result, mode):
    if mode == 'audit':
        return
    if not isinstance(result.get('digest'), str) or not re.fullmatch('[0-9a-f]{64}', result['digest']):
        raise ValueError('A complete response digest is required')
    if mode == 'unicode':
        if (result.get('referenceEqual') is not True or result.get('codePointsCovered') != 1114112
                or type(result.get('cases')) is not int or result['cases'] < 4000):
            raise ValueError('The complete Unicode reference corpus is required')
        return
    if mode in ('contract', 'contract-shared'):
        if (result.get('contractPassed') is not True or result.get('syntheticRows') != 10
                or type(result.get('queryCases')) is not int or result['queryCases'] < 13
                or result.get('oldDatasetReleased') is not True
                or result.get('mode') != ('shared' if mode == 'contract-shared' else 'standalone')):
            raise ValueError('The complete synthetic Research contract probe is required')
        return
    if (result.get('mode') != mode or result.get('rows') != 18324 or result.get('processors') != 2
            or result.get('maxHeapBytes') != 512 * 1024 ** 2):
        raise ValueError('Profile workload or JVM resource settings differ')
    for key in ('retainedCatalogBytes', 'initializeAllocatedBytes', 'initializeMillis'):
        value = result.get(key)
        if type(value) not in (int, float) or not math.isfinite(value) or value <= 0:
            raise ValueError('Positive finite profile measurements are required')


def identity():
    template = '{"id":{{json .Id}},"image":{{json .Image}},"startedAt":{{json .State.StartedAt}},"memory":{{json .HostConfig.Memory}}}'
    return json.loads(execute(['docker', 'inspect', '--format', template, 'gying-movie-backend-1']))


def owned(identifier, run_id):
    template = '{"id":{{json .Id}},"labels":{{json .Config.Labels}},"network":{{json .HostConfig.NetworkMode}},"memory":{{json .HostConfig.Memory}},"swap":{{json .HostConfig.MemorySwap}},"cpu":{{json .HostConfig.NanoCpus}},"ports":{{json .HostConfig.PortBindings}},"privileged":{{json .HostConfig.Privileged}},"readonly":{{json .HostConfig.ReadonlyRootfs}},"mounts":{{json .Mounts}},"status":{{json .State.Status}},"exit":{{json .State.ExitCode}},"oom":{{json .State.OOMKilled}}}'
    result = json.loads(execute(['docker', 'inspect', '--format', template, identifier]))
    if (not re.fullmatch('[0-9a-f]{64}', identifier) or result['id'] != identifier
            or result['labels'].get('com.gying.fixture') != KIND or result['labels'].get('com.gying.fixture.run') != run_id
            or result['network'] != 'none' or result['memory'] != 1024 ** 3 or result['swap'] != 1024 ** 3
            or result['cpu'] != 2 * 10 ** 9 or result['ports'] or result['privileged'] or not result['readonly']
            or any(mount['Type'] != 'bind' for mount in result['mounts'])):
        raise RuntimeError('Fixture identity/isolation differs; refusing cleanup')
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--family', choices=('CatalogResearchService', 'CatalogTextIndex'), required=True)
    parser.add_argument('--mode', choices=('legacy', 'research-legacy', 'ai-legacy', 'search-legacy', 'unicode', 'audit', 'contract', 'contract-shared'), required=True)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--input-sha256', required=True)
    parser.add_argument('--runtime', type=Path, required=True)
    parser.add_argument('--libraries', type=Path, help='Existing dependency directory; defaults to <runtime>/lib')
    parser.add_argument('--candidate-classes', type=Path, required=True)
    parser.add_argument('--probe-classes', type=Path, required=True)
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--pairs', type=int, choices=(1, 3), default=1)
    parser.add_argument('--run', action='store_true')
    args = parser.parse_args()
    if args.mode.startswith('contract') and args.family != 'CatalogResearchService':
        parser.error('Research contracts require the Research class family')
    repo = Path(execute(['git', 'rev-parse', '--show-toplevel']).decode().strip()).resolve()
    frozen, runtime, candidates, probes, java = (path.resolve(strict=True) for path in
            (args.input, args.runtime, args.candidate_classes, args.probe_classes, args.java))
    candidate_manifest = class_manifest(candidates, args.family)
    class_name = (PACKAGE / (args.family + '.class')).as_posix()
    runtime_jar = runtime / Path(ORIGIN).name
    if (not re.fullmatch('[0-9a-f]{64}', args.input_sha256) or sha256(frozen) != args.input_sha256
            or not 1 <= frozen.stat().st_size <= 64 * 1024 ** 2
            or not runtime_jar.is_file() or runtime_jar.stat().st_size > 128 * 1024 ** 2):
        raise ValueError('Use the frozen public input and current bounded runtime')
    production = identity()
    live_hash = execute(['docker', 'exec', production['id'], 'sha256sum', ORIGIN]).decode().split()[0]
    if sha256(runtime_jar) != live_hash:
        raise ValueError('Runtime JAR differs from production')
    live_libraries = execute(['docker', 'exec', production['id'], 'sh', '-ec', 'sha256sum /app/lib/*.jar']).decode().splitlines()
    expected_libraries = {line.split()[1].rsplit('/', 1)[-1]: line.split()[0] for line in live_libraries}
    library_directory, libraries = library_manifest(runtime, expected_libraries, args.libraries)
    with zipfile.ZipFile(runtime_jar) as archive:
        baseline_hash = hashlib.sha256(archive.read(class_name)).hexdigest()
    profile_files = sorted((probes / PACKAGE).glob('CatalogSnapshotProfile*.class'))
    if not 1 <= len(profile_files) <= 8 or not (probes / PACKAGE / 'CatalogSnapshotProfile.class').is_file():
        raise ValueError('Use the existing bounded catalog probe root')
    source = repo / 'tools/benchmarks/CatalogLoadedProfile.java'
    contract_source = repo / 'tools/benchmarks/CatalogResearchContractProfile.java' if args.mode.startswith('contract') else None
    protocol = {'production': production, 'runtimeJarSha256': live_hash, 'inputSha256': args.input_sha256,
                'family': args.family, 'mode': args.mode, 'libraries': libraries, 'librarySource': str(library_directory),
                'candidateClasses': candidate_manifest, 'baselineClassSha256': baseline_hash,
                'profileClasses': {path.name: sha256(path) for path in profile_files},
                'wrapperSourceSha256': sha256(source), 'driverSourceSha256': sha256(Path(__file__)),
                'contractSourceSha256': sha256(contract_source) if contract_source else None,
                'heapBytes': 512 * 1024 ** 2, 'containerBytes': 1024 ** 3, 'cpuCount': 2,
                'order': [['baseline', 'candidate'], ['candidate', 'baseline'], ['baseline', 'candidate']][:args.pairs],
                'limitations': ['Frozen JDBC is not live SQL, HTTP, production RSS, or task-cycle evidence',
                                'Unicode mode is correctness only', 'Every selected class must match its origin and SHA'],
                'productionReady': False}
    print(json.dumps({key: value for key, value in protocol.items() if key not in ('libraries', 'profileClasses')}, indent=2), flush=True)
    if not args.run:
        return 0
    output = args.output.resolve()
    if output.exists() or output.is_relative_to(repo):
        raise ValueError('Use a new external output directory')
    output.mkdir(parents=True)
    selected = output / 'candidate'
    probe = output / 'probe'
    (probe / PACKAGE).mkdir(parents=True)
    for name, expected in candidate_manifest.items():
        destination = selected / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(candidates / name, destination)
        if sha256(destination) != expected:
            raise ValueError('Candidate changed while freezing')
    for path in profile_files:
        shutil.copyfile(path, probe / PACKAGE / path.name)
    shutil.copyfile(source, output / source.name)
    shutil.copyfile(Path(__file__), output / Path(__file__).name)
    if contract_source:
        shutil.copyfile(contract_source, output / contract_source.name)
    (output / 'protocol.json').write_text(json.dumps(protocol, indent=2) + '\n', encoding='utf-8')
    javac = java.with_name('javac.exe' if os.name == 'nt' else 'javac')
    execute([str(javac), '--release', '17', '-encoding', 'UTF-8', '-g', '-parameters', '-cp',
             os.pathsep.join((str(runtime_jar), str(library_directory / '*'))), '-d', str(probe), str(output / source.name),
             *([str(output / contract_source.name)] if contract_source else [])])
    report = {'productionReady': False, 'runs': [], 'cleanup': [], 'productionChanged': None}
    try:
        for pair, modes in enumerate(protocol['order'], 1):
            for mode in modes:
                run_id = uuid.uuid4().hex[:12]
                destination = output / f'{pair}-{mode}'
                destination.mkdir()
                candidate = mode == 'candidate'
                expected = candidate_manifest[class_name] if candidate else baseline_hash
                command = ['docker', 'create', '--pull', 'never', '--network', 'none', '--read-only', '--cap-drop', 'ALL',
                           '--security-opt', 'no-new-privileges', '--user', '10001:10001', '--memory', '1g', '--memory-swap', '1g',
                           '--cpus', '2', '--pids-limit', '128', '--label', 'com.gying.fixture=' + KIND,
                           '--label', 'com.gying.fixture.run=' + run_id, '--tmpfs', '/tmp:rw,nosuid,size=64m,mode=1777',
                           '--mount', 'type=bind,source=' + str(probe) + ',target=/probe,readonly',
                           '--mount', 'type=bind,source=' + str(frozen) + ',target=/input.json,readonly',
                           '--mount', 'type=bind,source=' + str(destination) + ',target=/results']
                if candidate:
                    command += ['--mount', 'type=bind,source=' + str(selected) + ',target=/candidate,readonly']
                command += ['--entrypoint', 'java', production['image'], '-Xms128m', '-Xmx512m', '-XX:+UseG1GC',
                            '-XX:ActiveProcessorCount=2', '-Dfile.encoding=UTF-8', '-cp',
                            '/probe:' + ('/candidate:' if candidate else '') + ORIGIN + ':/app/lib/*',
                            'com.gying.movie.service.impl.CatalogLoadedProfile', 'com.gying.movie.service.impl.' + args.family,
                            expected, 'file:/candidate/' if candidate else 'file:' + ORIGIN,
                            args.mode, '/input.json', '/results/result.json']
                identifier = execute(command).decode().strip()
                try:
                    owned(identifier, run_id)
                    logs = subprocess.run(['docker', 'start', '--attach', identifier], capture_output=True, timeout=240)
                    (destination / 'java.log').write_bytes(logs.stdout + logs.stderr)
                    facts = owned(identifier, run_id)
                    if facts['status'] != 'exited' or facts['exit'] != 0 or facts['oom']:
                        raise RuntimeError('Catalog profile failed; inspect the isolated java.log')
                    result = json.loads((destination / 'result.json').read_text(encoding='utf-8'))
                    check_loaded(result, args.family, expected, candidate)
                    check_result(result, args.mode)
                    result.update(pair=pair, arm=mode)
                    report['runs'].append(result)
                    print(json.dumps({key: result[key] for key in ('pair', 'arm', 'loadedClass', 'digest') if key in result}), flush=True)
                finally:
                    facts = owned(identifier, run_id)
                    if facts['status'] == 'running':
                        execute(['docker', 'stop', '--time', '5', identifier], timeout=30)
                    execute(['docker', 'rm', identifier])
                    if execute(['docker', 'ps', '-aq', '--no-trunc', '--filter', 'id=' + identifier]).strip():
                        raise RuntimeError('Fixture remains after cleanup')
                    report['cleanup'].append({'id': identifier, 'removed': True})
        report['digestEqual'] = all(len({run.get('digest') for run in report['runs'] if run['pair'] == pair}) == 1
                                    for pair in range(1, args.pairs + 1))
        report['complete'] = len(report['runs']) == args.pairs * 2
        if (sha256(frozen) != args.input_sha256 or sha256(runtime_jar) != live_hash or sha256(source) != protocol['wrapperSourceSha256']
                or sha256(Path(__file__)) != protocol['driverSourceSha256'] or class_manifest(candidates, args.family) != candidate_manifest
                or class_manifest(selected, args.family) != candidate_manifest
                or library_manifest(runtime, libraries, library_directory) != (library_directory, libraries)
                or {path.name: sha256(path) for path in profile_files} != protocol['profileClasses']
                or {path.name: sha256(probe / PACKAGE / path.name) for path in profile_files} != protocol['profileClasses']
                or contract_source and sha256(contract_source) != protocol['contractSourceSha256']):
            raise RuntimeError('A frozen input/source/artifact changed')
    finally:
        report['productionChanged'] = identity() != production
        (output / 'summary.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    if report['productionChanged']:
        raise RuntimeError('Production identity changed during profiling')
    print(json.dumps({'summary': str(output / 'summary.json'), 'complete': report['complete'], 'digestEqual': report['digestEqual']}), flush=True)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
