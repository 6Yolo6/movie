#!/usr/bin/env python3
"""Compare offline catalog ownership in separate JVMs using frozen public JDBC rows."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import statistics
import subprocess


def execute(command, timeout=300):
    result = subprocess.run(command, capture_output=True, text=True, encoding='utf-8', timeout=timeout)
    if result.returncode:
        raise RuntimeError('Profile failed: ' + result.stderr[-5000:])
    return result.stdout


def compiled_digest(directory):
    files = sorted(directory.glob('Catalog*.class'))
    if not files:
        raise FileNotFoundError('Compile the existing backend before profiling')
    digest = hashlib.sha256()
    for file in files:
        digest.update(file.name.encode('utf-8'))
        digest.update(file.read_bytes())
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--libraries', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--repeats', type=int, default=3)
    args = parser.parse_args()
    if not 1 <= args.repeats <= 5:
        raise ValueError('Use 1–5 independent JVM pairs')
    repo = Path(execute(['git', 'rev-parse', '--show-toplevel']).strip()).resolve()
    java = args.java.resolve(strict=True)
    javac = java.with_name('javac.exe' if os.name == 'nt' else 'javac')
    source = repo / 'tools/benchmarks/CatalogSnapshotProfile.java'
    input_path = args.input.resolve(strict=True)
    libraries = args.libraries.resolve(strict=True)
    output = args.output.resolve()
    if output.exists():
        raise FileExistsError('Refusing to replace prior profile output')
    if not list(libraries.glob('spring-jdbc-*.jar')):
        raise ValueError('Use the existing backend runtime lib directory')
    input_hash = hashlib.sha256(input_path.read_bytes()).hexdigest()
    source_commit = execute(['git', 'rev-parse', 'HEAD']).strip()
    source_hash = hashlib.sha256(source.read_bytes()).hexdigest()
    compiled = repo / 'backend/target/classes/com/gying/movie/service/impl'
    compiled_hash = compiled_digest(compiled)
    output.mkdir(parents=True)
    classes = output / 'classes'
    classpath = os.pathsep.join([str(repo / 'backend/target/classes'), str(libraries / '*')])
    execute([str(javac), '-encoding', 'UTF-8', '-cp', classpath, '-d', str(classes), str(source)])
    classpath = os.pathsep.join([str(classes), classpath])
    options = ['-Xms128m', '-Xmx512m', '-XX:+UseG1GC', '-XX:ActiveProcessorCount=2', '-Dfile.encoding=UTF-8']
    results = []
    for iteration in range(args.repeats):
        modes = ['legacy', 'shared'] if iteration % 2 == 0 else ['shared', 'legacy']
        for mode in modes:
            destination = output / (mode + '-' + str(iteration + 1) + '.json')
            execute([str(java), *options, '-cp', classpath, 'com.gying.movie.service.impl.CatalogSnapshotProfile',
                     mode, str(input_path), str(destination)])
            result = json.loads(destination.read_text(encoding='utf-8'))
            results.append(result)
            print(json.dumps({key: result[key] for key in ['mode', 'rows', 'retainedCatalogBytes', 'initializeMillis', 'digest']}), flush=True)
    if hashlib.sha256(input_path.read_bytes()).hexdigest() != input_hash:
        raise RuntimeError('Frozen input changed during profiling')
    if compiled_digest(compiled) != compiled_hash or hashlib.sha256(source.read_bytes()).hexdigest() != source_hash:
        raise RuntimeError('Catalog implementation or benchmark changed during profiling')
    before = [result for result in results if result['mode'] == 'legacy']
    after = [result for result in results if result['mode'] == 'shared']
    metrics = {}
    for key in ['retainedCatalogBytes', 'initializeMillis', 'initializeAllocatedBytes']:
        old = statistics.median(result[key] for result in before)
        new = statistics.median(result[key] for result in after)
        metrics[key] = {'legacyMedian': old, 'sharedMedian': new, 'reductionPercent': (1 - new / old) * 100}
    for key in ['unchangedRefresh', 'warmWorkload']:
        metrics[key] = {mode: statistics.median(sample['millis'] for result in results if result['mode'] == mode
                                              for sample in result[key]) for mode in ['legacy', 'shared']}
    report = {'inputSha256': input_hash, 'sourceCommit': source_commit, 'benchmarkSourceSha256': source_hash,
              'compiledCatalogSha256': compiled_hash, 'jvmOptions': options, 'repeats': args.repeats, 'metrics': metrics,
              'allDigestsEqual': len({result['digest'] for result in results}) == 1,
              'oldGenerationsReleased': all(result['retainedPreviousGenerations'] == 0 for result in after),
              'idleConsumersOwnNoSnapshot': all(not result['idleAiOwnsSnapshot'] and not result['idleResearchOwnsSnapshot'] for result in after),
              'productionChanged': False, 'productionApproved': False,
              'limitations': ['Frozen JDBC adapter excludes actual SQL, network and database cost',
                                                         'Heap/allocation figures are not production RSS or cgroup peak memory',
                                                         'Small fixed workload is not a P95 or capacity result']}
    (output / 'summary.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(report, ensure_ascii=False), flush=True)
    if not report['allDigestsEqual'] or not report['oldGenerationsReleased'] or not report['idleConsumersOwnNoSnapshot']:
        raise RuntimeError('Offline equivalence or ownership gate failed')
    if metrics['retainedCatalogBytes']['reductionPercent'] < 20 and metrics['initializeAllocatedBytes']['reductionPercent'] < 20:
        raise RuntimeError('Neither retained catalog nor initialization allocation meets the 20% benefit gate')


if __name__ == '__main__':
    main()
