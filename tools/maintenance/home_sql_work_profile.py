"""Check the measured homepage SQL against the two actual HTTP artifacts."""
import hashlib
import heapq
import json
import math
import re
import statistics
import zipfile


CLASS = 'com/gying/movie/mapper/MovieMetadataMapper.class'
ORDER = (('baseline', 'top', 'merged'), ('merged', 'baseline', 'top'), ('top', 'merged', 'baseline'))
STAGES = (('full', 18324, 90), ('empty', 0, 0), ('other-null-case-time-ties', 266, 93),
          ('resources', 266, 92), ('null-only', 38, 8), ('small', 3, 3), ('restored', 18324, 90))
INPUTS = ('schema.json', 'queries.json', 'home_worker.py', 'catalog_revision_worker.py',
          'full_backend_heap_worker.py', 'guards.sql', 'driver', 'profile', 'fixture')


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(content):
    return hashlib.sha256(content).hexdigest()


def candidate_manifest(classes):
    target = classes / CLASS
    require(list(classes.rglob('*.class')) == [target] and target.is_file() and not target.is_symlink()
            and target.resolve().is_relative_to(classes.resolve()) and target.stat().st_size <= 2 * 1024 ** 2,
            'Only the reviewed homepage mapper class is allowed')
    content = target.read_bytes()
    require(content.startswith(b'\xca\xfe\xba\xbe\x00\x00\x00\x3d'), 'A Java 17 mapper class is required')
    return {CLASS: digest(content)}


def positive(value):
    return type(value) in (int, float) and math.isfinite(value) and value > 0


def recent_digest(rows):
    top = heapq.nlargest(9, rows, key=lambda movie: movie['heat'] or 0)
    require(len(top) == 9 and len({movie['heat'] for movie in top}) == 9, 'Expected unambiguous fixture heat ranks')
    projected = [(movie['id'], movie.get('summary')) for movie in top[:8]]
    return digest(json.dumps(projected, ensure_ascii=False, separators=(',', ':')).encode())


def check_http(rows, recent, samples):
    signature = None
    for row in rows:
        probes = row['homeProbes']
        require(list(probes) == ['cold', 'expired', 'restart'], 'Incomplete home cache observations')
        require(probes['expired']['minimumGapSeconds'] >= 66, 'Expired sample lacks a verified gap')
        for probe in probes.values():
            miss, hit = probe['requests']
            require((miss['phase'], hit['phase']) == ('miss', 'hit') and not hit['queries'] and len(miss['queries']) == 1
                    and miss['queries'][0]['ROWS_SENT'] == 90 and positive(miss['queries'][0]['TIMER_WAIT']),
                    'Homepage cache SQL count or duration differs')
            for item in (miss, hit):
                require(item['cacheControl'] == 'no-store' and item['recentDigest'] == recent and positive(item['httpMs'])
                        and positive(item['bytes']) and re.fullmatch('[0-9a-f]{64}', item['digest']), 'Invalid home response')
                require(set(item['fetches']) == {'movie_metadata', 'resource_link'}
                        and all(positive(value) if item is miss else value == 0 for value in item['fetches'].values()),
                        'Unexpected fixture table reads')
                if signature is None:
                    signature = item['digest']
                require(item['digest'] == signature, 'Homepage data changed across phases, users or arms')
        load, = [item for item in row['loads'] if item['case'] == 'home']
        require(load['digest'] == digest((signature * samples).encode()), 'Homepage load differs from anonymous probe')
    return {'digest': signature, 'recentDigest': recent, 'requests': len(rows) * 6, 'queryCount': len(rows) * 3}


def check_measurements(runs):
    require(len(runs) == 9, 'Three complete rotated rounds are required')
    pairs = []
    for index, order in enumerate(ORDER):
        batch = runs[3 * index:3 * index + 3]
        require(tuple(row['kind'] for row in batch) == order, 'Unexpected SQL workload order')
        for row in batch:
            samples = row['rawMs']
            require(row['count'] == len(samples) == 20 and all(map(positive, samples))
                    and positive(row['mysqlCpuMs']) and positive(row['workerCpuMs']), 'Invalid SQL sample or CPU value')
            require(row['medianMs'] == statistics.median(samples) and row['p95Ms'] == sorted(samples)[18],
                    'SQL quantiles differ from the raw observations')
        old, new = batch[order.index('baseline')], batch[order.index('merged')]
        ratio = new['mysqlCpuMs'] / old['mysqlCpuMs']
        require(ratio <= .8 and new['p95Ms'] <= old['p95Ms'] + max(2, .05 * old['p95Ms']),
                'Homepage SQL missed its 20% database CPU reduction or P95 gate')
        pairs.append({'round': index + 1, 'databaseCpuRatio': ratio, 'baselineP95Ms': old['p95Ms'],
                      'candidateP95Ms': new['p95Ms'], 'baselineMedianMs': old['medianMs'], 'candidateMedianMs': new['medianMs']})
    return pairs


def check_contracts(report):
    checks = report['check']['contracts'] + report['boundaries']['contracts'] + [report['boundaries']['restored']]
    require([(row['stage'], row['overall'], row['rows']) for row in checks] == list(STAGES), 'Incomplete SQL boundaries')
    for row in checks:
        responses = row['response']
        require(set(responses) == set(ORDER[0]) and len(set(responses.values())) == 1
                and re.fullmatch('[0-9a-f]{64}', responses['baseline']), 'Different SQL response fields or order')
    require(checks[0]['response'] == checks[-1]['response'] and checks[2]['response'] != checks[3]['response']
            and checks[0]['response']['baseline'] == report['measure']['reference'], 'Inconsistent SQL control response')
    for key in ('sourceDigest', 'resourceDigest'):
        before = report['beforeAudit'][key]
        require(re.fullmatch('[0-9a-f]{64}', before) and before == report['afterAudit'][key], 'Fixture did not roll back')


def check_fixture(report, images):
    require(report['complete'] is True and report['productionChanged'] is False and report['before'] == report['after'],
            'Incomplete SQL run or production changed')
    require(report['before']['gying-movie-backend-1']['image'] == images['backend']
            and all(report['images'][role] == images[role] for role in ('mysql', 'worker')), 'SQL and HTTP images differ')
    require(report['seed']['movies'] == 18324 and report['seed']['resources'] == 28347
            and report['seed']['guards'] == {'BEFORE': 4}, 'Incomplete catalog or guards')
    require(report['check']['conditions'] == report['measure']['conditions'] == report['boundaries']['conditions']
            and report['measure']['conditions']['version'] == report['seed']['engine']['version'], 'SQL environment changed')
    mysql, worker = report['mysql'], report['worker']
    require(mysql['network'] == 'none' and not mysql['mounts'] and worker['network'] == 'container:' + mysql['id']
            and all(not mount['RW'] for mount in worker['mounts']), 'SQL isolation changed')
    for actor in (mysql, worker):
        require(actor['labels']['com.gying.fixture.run'] == report['run'] and actor['readonly'] and not actor['ports']
                and not actor['privileged'], 'Unverified SQL fixture ownership')
    require(len(report['cleanup']) == 2 and {row['id'] for row in report['cleanup'] if row['removed'] is True}
            == {mysql['id'], worker['id']} and mysql['id'] != worker['id'], 'SQL fixture cleanup incomplete')
    for step in ('seed', 'beforeAudit', 'check', 'boundaries', 'measure', 'afterAudit'):
        for suffix in ('Counters', 'Worker'):
            events = report[step + suffix]['memoryEvents']
            require(events['oom'] == events['oom_kill'] == 0, 'SQL fixture memory limit exceeded')


def load_screen(path, source, candidate, catalog_sha, images):
    path = path.resolve(strict=True)
    require(path.stat().st_size <= 2 * 1024 ** 2, 'SQL report exceeds budget')
    raw = path.read_bytes()
    report = json.loads(raw)
    check_fixture(report, images)
    check_contracts(report)
    pairs = check_measurements(report['measure']['runs'])
    require(report['hashes']['catalog.json'] == catalog_sha, 'SQL and HTTP catalogs differ')
    for name in INPUTS:
        item = path.parent / (name if name.endswith('.json') else 'source-' + name)
        require(not item.is_symlink() and item.stat().st_size <= 2 * 1024 ** 2, 'Invalid SQL input')
        content = item.read_bytes()
        require(digest(content) == report['hashes'][name], 'Frozen SQL input changed: ' + name)
        if name == 'queries.json':
            queries = json.loads(content)
    for kind, jar in (('baseline', source), ('merged', candidate)):
        with zipfile.ZipFile(jar) as archive:
            mapper = archive.read(CLASS)
        query = queries[kind].encode('ascii')
        require(query.startswith(b'WITH ') and mapper.count(b'\x01' + len(query).to_bytes(2, 'big') + query) == 1,
                'Mapper does not contain the measured SQL')
        require(digest(mapper) == report['mapperClasses'][kind], 'Measured mapper bytes changed')
    require(digest(source.read_bytes()) == report['runtimeJarSha256'], 'SQL runtime differs')
    return {'complete': True, 'productionChanged': False, 'productionReady': False,
            'runtimeJarSha256': report['runtimeJarSha256'], 'candidateClasses': {CLASS: report['mapperClasses']['merged']},
            'evidenceSha256': digest(raw), 'acceptance': {'screenPassed': True, 'pairs': pairs}}
