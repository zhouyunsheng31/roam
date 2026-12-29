"""Regression test for both published v1 histories. Only synthetic, temporary Pi homes."""
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import sqlite3
import subprocess
import tempfile
import time

RUNTIME = Path(__file__).resolve().parents[1] / 'runtime/pi-roam-1.12.0'
NODE = os.environ.get('NODE26') or shutil.which('node')
TABLE = 'pi.home.state-store:pi.home.state'


def start(home, broken=False):
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]
    with tempfile.TemporaryFile() as log:
        proc = subprocess.Popen([NODE, RUNTIME / 'dist/pi-roam.js', '--dir', home / '.pi/roam',
                                 '--port', str(port), 'server'], start_new_session=True,
                                env={'PATH': str(Path(NODE).parent) + os.pathsep + os.environ['PATH'],
                                     'HOME': str(home), 'LANG': 'C.UTF-8'}, stdout=log, stderr=log)
        try:
            for _ in range(600):
                data = os.pread(log.fileno(), 1024 * 1024, 0)
                if broken and b'a history edited in place' in data:
                    return
                if not broken and b'Open http' in data:
                    assert b'activation_failed' not in data
                    return
                if proc.poll() is not None:
                    break
                time.sleep(.1)
            raise AssertionError('Expected Home startup outcome not observed')
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGTERM)
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid, signal.SIGKILL)
                    proc.wait()


def snapshot(db):
    with sqlite3.connect(db) as c:
        definition = json.loads(c.execute('SELECT definition FROM chord_tables WHERE name=?', (TABLE,)).fetchone()[0])
        state, row, cell = c.execute(f'SELECT state,"$v","state$v" FROM "{TABLE}"').fetchone()
        return definition, json.loads(state), row, cell


with tempfile.TemporaryDirectory() as tmp:
    seed = Path(tmp) / 'seed'
    seed.mkdir()
    start(seed)
    relative = '.pi/roam/server/store.sqlite'
    current, _, rv, cv = snapshot(seed / relative)
    assert current['version'] == rv == cv == 2 and current['fingerprint'] == 'ab328b25186dcfde'
    for case, schema, table in [('old', '413424621c199e39', '3b5274e540b92f3a'),
                                ('color', 'e9d779dc8421f547', 'a02d042cb7ca8d77'),
                                ('repaired', 'e9d779dc8421f547', 'a02d042cb7ca8d77'),
                                ('unknown', '413424621c199e39', '0000000000000000')]:
        home = Path(tmp) / case
        db = home / relative
        db.parent.mkdir(parents=True)
        # Test-only fixture, never a live user's DB. The two releases share the physical columns.
        with sqlite3.connect(seed / relative) as source, sqlite3.connect(db) as c:
            source.backup(c)
            definition = dict(current, version=1, fingerprint=table, columns={
                'desktop': {'type': 'str'}, 'state': {'type': 'json', 'version': 1, 'fingerprint': schema}})
            state = dict(version=23, theme='A', avatar='orange', wallpaper={'kind': 'preset', 'id': 'midnight'},
                         pages=[[None, 'pi.home.settings', 'pi.coding.app']], apps=[])
            if case == 'color':
                state['themeColor'] = 'jade'
            c.execute('UPDATE chord_tables SET definition=? WHERE name=?', (json.dumps(definition), TABLE))
            c.execute(f'UPDATE "{TABLE}" SET state=?,"$v"=1,"state$v"=1', (json.dumps(state),))
        start(home, broken=case == 'unknown')
        if case == 'unknown':
            assert snapshot(db) == (definition, state, 1, 1)
        else:
            state.setdefault('themeColor', 'coast')
            assert snapshot(db) == (current, state, 2, 2)
            start(home)
            assert snapshot(db) == (current, state, 2, 2)
        print(case, 'PASS', flush=True)
