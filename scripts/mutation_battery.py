#!/usr/bin/env python3
"""One Android mutation at a time: exact anchors, named test failures, SHA-256 restoration.

Usage: python3 scripts/mutation_battery.py scripts/mutations/block_sync.json
A mutation may name its test class in "tests" (default: *BlockSync*Test).
Runs the real host core through Gradle. JSON is human-edited test configuration.
Commit mutation targets first; no concurrent edits to Kotlin sources during a run.
"""
import hashlib
import json
from pathlib import Path
import signal
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent.parent
SOURCES = ROOT / 'app/src'
RESULTS = ROOT / 'app/build/test-results/testDebugUnitTest'


def digest(data):
    return hashlib.sha256(data).hexdigest()


def snapshot():
    return {p: digest(p.read_bytes()) for p in SOURCES.rglob('*.kt')}


def reports_of(tests):
    return [p for name in tests for p in RESULTS.glob(f'TEST-*{name}.xml')]


def run(tests):
    # A compiler failure must not look like the preceding mutation's failed test.
    for path in reports_of(tests):
        path.unlink()
    result = subprocess.run(
        ['./gradlew', '-q', '--console=plain', ':app:testDebugUnitTest', *(a for name in tests for a in ('--tests', f'*{name}'))],
        cwd=ROOT, capture_output=True, text=True, timeout=300,
    )
    reports = [ET.parse(p).getroot() for p in reports_of(tests)]
    failures = [case.attrib['name'] for report in reports for case in report.findall('testcase')
                if case.find('failure') is not None or case.find('error') is not None]
    count = sum(int(r.attrib['tests']) - int(r.attrib.get('skipped', 0)) for r in reports)
    if count == 0 or bool(result.returncode) != bool(failures):
        raise RuntimeError(f'invalid run (exit {result.returncode}, {count} tests):\n{(result.stdout + result.stderr)[-5000:]}')
    return failures


def main():
    mutations = json.loads((ROOT / sys.argv[1]).read_text())
    if not mutations or len({m['name'] for m in mutations}) != len(mutations):
        raise RuntimeError('empty spec or duplicate names')
    tests_of = [m.get('tests', 'BlockSync*Test') for m in mutations]
    every = sorted(set(tests_of))
    originals = {}
    for mutation in mutations:
        path = (ROOT / mutation['file']).resolve()
        if SOURCES not in path.parents:
            raise RuntimeError(f'not an app source: {path}')
        status = subprocess.check_output(['git', 'status', '--porcelain', '--', str(path)], cwd=ROOT, text=True)
        if status.strip():
            raise RuntimeError(f'commit {path} before mutation checking')
        originals[path] = path.read_bytes()
        if originals[path].decode().count(mutation['find']) != 1 or mutation['find'] == mutation['replace']:
            raise RuntimeError(f'unapplied mutation: {mutation["name"]}')
    watched = snapshot()
    print('baseline', flush=True)
    if run(every) or snapshot() != watched:
        raise RuntimeError('baseline is red or sources changed')
    outcomes = []
    for mutation, tests in zip(mutations, tests_of):
        path = ROOT / mutation['file']
        original = originals[path]
        if digest(path.read_bytes()) != digest(original):
            raise RuntimeError(f'{path} no longer matches its initial hash')
        print(f'mutation: {mutation["name"]}', flush=True)
        try:
            path.write_bytes(original.decode().replace(mutation['find'], mutation['replace'], 1).encode())
            failures = run([tests])
        finally:
            path.write_bytes(original)
            if digest(path.read_bytes()) != digest(original):
                raise RuntimeError(f'restore failed: {path}')
        if snapshot() != watched:
            raise RuntimeError('another Kotlin source changed during the battery')
        outcomes.append(bool(failures))
        print(('KILLED: ' + ', '.join(failures)) if failures else 'SURVIVED', flush=True)
    print('final baseline on restored sources', flush=True)
    if run(every) or snapshot() != watched:
        raise RuntimeError('restored baseline did not pass')
    print(f'BATTERY: {sum(outcomes)}/{len(outcomes)} killed; baseline and restored tree PASS', flush=True)
    return 0 if all(outcomes) else 1


if __name__ == '__main__':
    def interrupted(signum, frame):
        raise KeyboardInterrupt(f'interrupted by signal {signum}')
    signal.signal(signal.SIGTERM, interrupted)
    try:
        sys.exit(main())
    except (Exception, KeyboardInterrupt) as error:
        print(f'ABORTED: {error}', flush=True)
        sys.exit(2)
