"""Bind publisher lifecycle source claims to the unchanged running image without reading account data."""

import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
import subprocess


FILES = ('index.mjs', 'weibo-sso-login.mjs', 'weibo-web.mjs', 'publish-task.mjs', 'publish-qq.mjs', 'security.mjs')
CONTAINER = 'gying-movie-social-publisher-1'


def command(arguments):
    return subprocess.run(arguments, capture_output=True, timeout=30, check=True).stdout


def identity():
    facts = json.loads(command(['docker', 'inspect', CONTAINER]))[0]
    if not facts['State']['Running'] or facts['Config']['WorkingDir'] != '/app':
        raise ValueError('Publisher must match the declared running application directory')
    return {'id': facts['Id'], 'image': facts['Image'], 'startedAt': facts['State']['StartedAt'],
            'mounts': sorted([{'type': mount['Type'], 'destination': mount['Destination'], 'writable': mount['RW']}
                              for mount in facts['Mounts']], key=lambda row: row['destination'])}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', required=True, type=Path)
    arguments = parser.parse_args()
    repo = Path(command(['git', 'rev-parse', '--show-toplevel']).decode().strip()).resolve()
    output = arguments.output.resolve()
    if output.exists() or output == repo or output.is_relative_to(repo):
        raise ValueError('Use a new evidence directory outside the workspace')
    before = identity()
    script = ("const fs=require('node:fs'),crypto=require('node:crypto');"
              "const names=JSON.parse(process.argv[1]);"
              "const digest=data=>crypto.createHash('sha256').update(data).digest('hex');"
              "const files=Object.fromEntries(names.map(name=>{const data=fs.readFileSync('/app/'+name);return[name,{sha256:digest(data),lfSha256:digest(data.toString('utf8').replace(/\\r\\n/g,'\\n'))}];}));"
              "console.log(JSON.stringify({node:process.version,files}));")
    runtime = json.loads(command(['docker', 'exec', before['id'], 'node', '-e', script, json.dumps(FILES)]))
    if set(runtime['files']) != set(FILES):
        raise ValueError('Publisher source receipt omitted a required module')
    paths = ['social-publisher/' + name for name in FILES]
    commits = command(['git', 'log', '-25', '--format=%H', '--', *paths]).decode().splitlines()
    matched, frozen = {}, {}
    for name in FILES:
        for commit in commits:
            observed = subprocess.run(['git', 'show', commit + ':social-publisher/' + name], capture_output=True, timeout=30)
            if observed.returncode or len(observed.stdout) > 128 * 1024:
                continue
            normalized = observed.stdout.replace(b'\r\n', b'\n')
            if hashlib.sha256(normalized).hexdigest() == runtime['files'][name]['lfSha256']:
                for style, contents in (('git', observed.stdout), ('lf', normalized), ('crlf', normalized.replace(b'\n', b'\r\n'))):
                    if hashlib.sha256(contents).hexdigest() == runtime['files'][name]['sha256']:
                        matched[name] = {'sha256': runtime['files'][name]['sha256'], 'commit': commit, 'lineEndings': style}
                        frozen[name] = contents
                        break
                if name in matched:
                    break
        if name not in matched:
            raise ValueError('Publisher runtime module has no exact reviewed Git source')
    observed = command(['docker', 'top', before['id'], '-eo', 'pid,ppid,comm']).decode().splitlines()
    if not observed or observed[0].split() != ['PID', 'PPID', 'COMMAND']:
        raise ValueError('Publisher command-name-only process inventory differs')
    processes = [line.split(maxsplit=2)[2] for line in observed[1:]]
    after = identity()
    if before != after:
        raise ValueError('Publisher identity or storage changed during the bounded audit')
    output.mkdir(parents=True)
    for name, contents in frozen.items():
        (output / name).write_bytes(contents)
    result = {'collectedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'publisher': before,
              'runtime': runtime['node'], 'source': matched, 'observedProcessNames': processes,
              'toolSha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              'productionChanged': False, 'accountDataRead': False, 'loginTriggered': False,
              'publicationTriggered': False, 'dutyCycleProven': False, 'stopAdmitted': False,
              'limitations': ['Process names are one instantaneous observation, not a busy-time trace',
                              'Source ownership does not prove persisted sessions are valid or crash-safe',
                              'Backend caller timeouts and deployed bytecode are not verified by this audit']}
    (output / 'tool.py').write_bytes(Path(__file__).read_bytes())
    (output / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps(result, indent=2), flush=True)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
