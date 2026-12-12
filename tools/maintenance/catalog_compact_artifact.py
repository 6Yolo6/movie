"""Bind compact Research artifacts to raw contracts and object-cost evidence; no deployment."""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import zipfile

from catalog_loaded_profile import check_loaded, check_result, class_manifest
from catalog_tokenizer_artifact import archive_entries, read_json, sha256


FAMILY = 'CatalogResearchService'
PREFIX = 'com/gying/movie/service/impl/' + FAMILY
MAIN = PREFIX + '.class'


def verify_overlay(source, candidate):
    with zipfile.ZipFile(source) as before, zipfile.ZipFile(candidate) as after:
        archive_entries(before)
        archive_entries(after)
        if not set(before.namelist()).issubset(after.namelist()):
            raise ValueError('Do not remove runtime entries')
        changed, classes = [], {}
        for name in after.namelist():
            content = after.read(name)
            original = before.read(name) if name in before.namelist() else None
            permitted = name == MAIN or name.startswith(PREFIX + '$') and '/' not in name[len(PREFIX):] and name.endswith('.class')
            if permitted:
                classes[name] = hashlib.sha256(content).hexdigest()
            if original == content:
                continue
            if (not permitted or not 8 <= len(content) <= 2 * 1024 ** 2 or content[:4] != b'\xca\xfe\xba\xbe'
                    or struct.unpack('>HH', content[4:8]) != (0, 61)):
                raise ValueError('Only Java 17 Research class-family entries may change')
            for attribute in (b'LineNumberTable', b'LocalVariableTable', b'MethodParameters'):
                if original is not None and attribute in original and attribute not in content:
                    raise ValueError('Existing compilation metadata was lost')
            changed.append(name)
        if MAIN not in changed or not 1 <= len(classes) <= 8:
            raise ValueError('Use the bounded nonempty compact Research overlay')
    return {'sourceJarSha256': sha256(source), 'candidateJarSha256': sha256(candidate),
            'candidateClasses': classes, 'changedEntries': sorted(changed), 'unrelatedEntriesPreserved': True,
            'compilationMetadataPreserved': True, 'productionReady': False}


def load_screen(screen_root, gate_path):
    gate = read_json(gate_path)
    expected_limits = {'responseDigestEqual': True, 'retainedCatalogRatioMax': .9,
                       'initializeAllocatedRatioMax': 1.05, 'initializeProcessCpuRatioMax': 1.05}
    if (gate.get('perPair') != expected_limits or gate.get('pairs') != 3 or gate.get('cpuCount') != 2
            or gate.get('heapBytes') != 536870912 or gate.get('containerBytes') != 1073741824):
        raise ValueError('Compact Research screening limits differ')
    expected_manifest = None

    def verify(directory, mode, count):
        nonlocal expected_manifest
        protocol, report = read_json(directory / 'protocol.json'), read_json(directory / 'summary.json')
        if (protocol.get('family') != FAMILY or protocol.get('mode') != mode
                or protocol.get('runtimeJarSha256') != gate['baselineRuntimeJarSha256']
                or protocol.get('candidateClasses', {}).get(MAIN) != gate['candidateOuterClassSha256']
                or protocol.get('inputSha256') != gate['inputSha256'] or protocol.get('cpuCount') != gate['cpuCount']
                or protocol.get('heapBytes') != gate['heapBytes'] or protocol.get('containerBytes') != gate['containerBytes']
                or report.get('complete') is not True or report.get('digestEqual') is not True
                or report.get('productionChanged') is not False or len(report.get('runs', [])) != count):
            raise ValueError('Incomplete or incompatible compact Research evidence')
        if expected_manifest is not None and expected_manifest != protocol['candidateClasses']:
            raise ValueError('Prerequisite candidates differ')
        expected_manifest = protocol['candidateClasses']
        arms = {}
        for run in report['runs']:
            key = run.get('pair'), run.get('arm')
            if key in arms or type(key[0]) is not int or not 1 <= key[0] <= count // 2 or key[1] not in ('baseline', 'candidate'):
                raise ValueError('Raw paired arms are missing or duplicated')
            raw = read_json(directory / f'{key[0]}-{key[1]}' / 'result.json')
            if raw != {name: value for name, value in run.items() if name not in ('pair', 'arm')}:
                raise ValueError('Raw results differ from their summary')
            check_result(raw, mode)
            check_loaded(raw, FAMILY, protocol['candidateClasses'][MAIN] if key[1] == 'candidate'
                         else protocol['baselineClassSha256'], key[1] == 'candidate')
            arms[key] = raw
        for pair in range(1, count // 2 + 1):
            if arms[pair, 'baseline']['digest'] != arms[pair, 'candidate']['digest']:
                raise ValueError('Responses differ within a pair')
        return arms

    pairs = verify(screen_root, 'research-legacy', 6)
    ratios = []
    for pair in range(1, 4):
        old, new = pairs[pair, 'baseline'], pairs[pair, 'candidate']
        for run in (old, new):
            cpu = run.get('initializeProcessCpuMillis')
            if run.get('sourceQueries') != 1 or type(cpu) not in (int, float) or not 0 < cpu < float('inf'):
                raise ValueError('Complete finite CPU and workload counts are required')
        row = {'pair': pair, 'retainedRatio': new['retainedCatalogBytes'] / old['retainedCatalogBytes'],
               'allocationRatio': new['initializeAllocatedBytes'] / old['initializeAllocatedBytes'],
               'cpuRatio': new['initializeProcessCpuMillis'] / old['initializeProcessCpuMillis']}
        if row['retainedRatio'] > .9 or row['allocationRatio'] > 1.05 or row['cpuRatio'] > 1.05:
            raise ValueError('Compact Research failed a paired object-cost gate')
        ratios.append(row)
    parent = screen_root.parent
    for directory, mode in [('catalog-research-compact-contract-v2-20261212', 'contract'),
                            ('catalog-research-compact-contract-shared-v2-20261212', 'contract-shared'),
                            ('catalog-research-compact-full-current-20261212', 'legacy')]:
        verify(parent / directory, mode, 2)
    return {'complete': True, 'productionChanged': False, 'runtimeJarSha256': gate['baselineRuntimeJarSha256'],
            'candidateClasses': expected_manifest, 'acceptance': {'screenPassed': True, 'pairs': ratios},
            'gateSha256': sha256(gate_path), 'productionReady': False}


def patch(source, classes, screen_root, gate, destination):
    screen = load_screen(screen_root, gate)
    manifest = class_manifest(classes, FAMILY)
    if sha256(source) != screen['runtimeJarSha256'] or manifest != screen['candidateClasses']:
        raise ValueError('Only the screened runtime/candidate may be packaged')
    if destination.exists():
        raise ValueError('Never overwrite an existing artifact')
    with zipfile.ZipFile(source) as original:
        entries = archive_entries(original)
        with zipfile.ZipFile(destination, 'x') as target:
            for entry in entries:
                content = (classes / entry.filename).read_bytes() if entry.filename in manifest else original.read(entry)
                target.writestr(entry, content)
            for name in set(manifest) - set(original.namelist()):
                target.writestr(name, (classes / name).read_bytes())
    report = verify_overlay(source, destination)
    if report['candidateClasses'] != manifest:
        raise ValueError('Packaged classes differ from the screened artifact')
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-jar', type=Path, required=True)
    parser.add_argument('--classes', type=Path, required=True)
    parser.add_argument('--screen-root', type=Path, required=True)
    parser.add_argument('--gate', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    if args.output.exists():
        raise ValueError('Use a new external artifact directory')
    load_screen(args.screen_root, args.gate)
    args.output.mkdir(parents=True)
    report = patch(args.source_jar, args.classes, args.screen_root, args.gate, args.output / 'candidate.jar')
    (args.output / 'manifest.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(report, indent=2))


if __name__ == '__main__':
    main()
