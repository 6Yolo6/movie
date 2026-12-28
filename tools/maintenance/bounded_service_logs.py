"""Bounded, read-only Docker log access for local aggregate reports."""
import re
import subprocess
import threading

MAX_BYTES = 64 * 1024 * 1024
MAX_LINES = 12_000
IDENTITY = '{{.Id}} {{.Image}} {{.State.StartedAt}} {{.State.Running}}'


def identity(name):
    result = subprocess.run(['docker', 'inspect', '--format', IDENTITY, name],
                            capture_output=True, timeout=10)
    match = re.fullmatch(rb'([a-f0-9]{64}) (sha256:[a-f0-9]{64}) ([0-9T:.Z-]+) true',
                         result.stdout.strip())
    if result.returncode or not match:
        raise RuntimeError('Expected a running service with a stable identity')
    return tuple(part.decode('ascii') for part in match.groups())


def bounded_lines(stream):
    remaining = MAX_BYTES
    while True:
        line = stream.readline(remaining + 1)
        if not line:
            break
        remaining -= len(line)
        if remaining < 0:
            raise ValueError('Service log byte budget exceeded')
        yield line


def read_report(name, summarize, *, window=None):
    """Consume stdout once. Never publish partial results on truncation, timeout or restart."""
    before = identity(name)
    container, image, started = before
    options = ['--tail', str(MAX_LINES)]
    if window is not None:
        # One extra row lets a requested time slice fail closed instead of silently dropping events.
        options = ['--tail', str(MAX_LINES + 1), '--since', window[0], '--until', window[1]]
    expired = threading.Event()
    with subprocess.Popen(['docker', 'logs', *options, container], stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT) as process:
        def timeout():
            expired.set()
            process.kill()

        timer = threading.Timer(30, timeout)
        timer.start()
        try:
            def lines():
                for number, line in enumerate(bounded_lines(process.stdout), 1):
                    if window is not None and number > MAX_LINES:
                        raise ValueError('Too many log lines; use a shorter window')
                    yield line

            report = summarize(lines())
            if process.wait() or expired.is_set():
                raise RuntimeError('Service log read failed or timed out')
        finally:
            timer.cancel()
            if process.poll() is None:
                process.kill()
    if identity(name) != before:
        raise RuntimeError('Service identity changed during the observation')
    return {'container': container, 'image': image, 'startedAt': started, **report}
