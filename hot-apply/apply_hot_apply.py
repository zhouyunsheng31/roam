#!/usr/bin/env python3
"""Make explicit Pi Roam Apply re-read built-in plugin sources in an installed (fixed) root.

Only patches a payload staging root (the directory holding opt/pi-roam and, after
boot-perf/apply_prewarm.py, opt/pi-roam-cache).  It never writes the shared runtime,
/opt/pi-roam, or any global installation.

Root cause fixed (Pi Roam 1.12.0, Chord plugins bundled in dist/main.js):
  * For a root marked `installed` (the shipped /opt/pi-roam/plugins root in a
    release package), PluginsComponent caches the root's first discovery forever
    (`#installed`), and PluginWatcher never watches or compares its files
    (`record.watched === false`).
  * Consequently, after a built-in plugin source edit, `pi-roam apply` sees no
    dirty plugin, builds nothing, and keeps serving the old page bundle.
Patch (two idempotent string replacements in <staging>/opt/pi-roam/dist/main.js):
  1. PluginWatcher.refreshInstalled(context): hashes the recorded input files of
     installed-root running records on disk; changed plugins are latched dirty.
     This runs only during an explicit full Apply, not on a timer / cold boot.
  2. PluginsComponent.#apply: for a full Apply (not targeted applyOnly), clear the
     cached installed-root listings before discovery, then call refreshInstalled.
     Discovery therefore re-reads the built-in plugin folder/package.json, and
     changed content (or added/removed/renamed facets) is rebuilt; FacetCache still
     validates each input's content hash, so unchanged prewarmed facets hit and
     changed ones miss and are rebuilt.

Usage:
  python3 apply_hot_apply.py --staging-root /path/to/payload_staging_root
Idempotent: a second run reports `already-patched`.
CLI answer fix (same file, marker pi-roam-hot-apply-cli-v1): `pi-roam apply`
used to print the failure diagnostics but still exit 0 and end with the success
line `applied` (its handler only treated a stopped step as an error, not a host
reload failure or a build no host ran). The patched CLI checks the record's host
failures/unreported builds, keeps every diagnostic line, exits non-zero and ends
with `pi-roam: the apply failed (see the lines above)` instead of `applied`.
Successful applies keep the exact previous lines, exit 0 and trailing `applied`.

Prewarm: works before or after boot-perf/apply_prewarm.py; it does not touch the
FacetCache anchor or the prebuilt cache files.
"""
import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile

MARK = '/* pi-roam-hot-apply-v1 */'
ANCHOR_VERIFY = 'verify(context){return this.#files.verify(context)}'
REPLACE_VERIFY = (
    ANCHOR_VERIFY
    + MARK
    + 'async refreshInstalled(context){'
    + 'if(this.#closed)return[];'
    + 'let names3=new Set;'
    + 'for(let[key2,record3]of this.#records.records()){'
    + 'if(record3.watched)continue;'
    + 'for(let[file,hash]of record3.inputs){'
    + 'let now;try{now=contentHash(await readFile7(file))}catch{now=void 0}'
    + 'if(now!==hash){names3.add(record3.plugin.name);break}'
    + '}'
    + '}'
    + 'return names3.size>0&&this.#latch([...names3]),[...names3]'
    + '}'
)
ANCHOR_APPLY = (
    'let own=this.#own.context.abortSignal,live2=withAbortSignal(own,context);'
    'await this.#watcher.verify(live2);'
    'let built=await this.#build(this.state.value.dirty.filter(which),which,live2);'
)
REPLACE_APPLY = (
    'let own=this.#own.context.abortSignal,live2=withAbortSignal(own,context);'
    'which===EVERY_PLUGIN&&(this.#installed.clear(),await this.#watcher.refreshInstalled(live2));'
    'await this.#watcher.verify(live2);'
    'let built=await this.#build(this.state.value.dirty.filter(which),which,live2);'
)
CLI_MARK = '/* pi-roam-hot-apply-cli-v1 */'
ANCHOR_CLI = (
    'let applied2=reply.answer.value;for(let line2 of applied2.lines)console.log(line2);'
    'if(applied2.stopped!==null)throw new Error(`pi-roam: the apply stopped at its ${applied2.stopped.step} step`);'
    'console.log("applied")'
)
REPLACE_CLI = (
    'let applied2=reply.answer.value;for(let line2 of applied2.lines)console.log(line2);'
    'if(applied2.stopped!==null)throw new Error(`pi-roam: the apply stopped at its ${applied2.stopped.step} step`);'
    + CLI_MARK +
    'let failed295=(applied2.steps??[]).some(({hosts,unreported=[]})=>'
    'unreported.length>0||hosts.some(host=>host.kind==="failed"||(host.kind==="reloaded"&&host.failed.length>0)));'
    'if(failed295)throw new Error("pi-roam: the apply failed (see the lines above)");'
    'console.log("applied")'
)
PREWARM_MARK = '/* pi-roam-facet-cache-v1 */'


def die(msg):
    print('ERROR: ' + msg, file=sys.stderr)
    sys.exit(1)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--staging-root', required=True, help='payload staging root containing opt/pi-roam')
    ap.add_argument('--node', default=os.environ.get('NODE26') or shutil.which('node') or 'node')
    ap.add_argument('--json', action='store_true')
    args = ap.parse_args()
    args.node = os.path.realpath(shutil.which(args.node) or args.node)

    staging = os.path.realpath(args.staging_root)
    if staging in ('/', '/opt', '/opt/pi-roam'):
        die(f'refusing staging root {staging}: must be a payload staging directory, never a live root')
    pi_root = os.path.join(staging, 'opt', 'pi-roam')
    main_js = os.path.join(pi_root, 'dist', 'main.js')
    pkg_path = os.path.join(pi_root, 'package.json')
    if not os.path.isfile(pkg_path) or not os.path.isfile(main_js):
        die(f'no Pi Roam package under {pi_root} (expected package.json + dist/main.js)')
    if os.path.commonpath([staging, pi_root]) != staging:
        die(f'opt/pi-roam escapes staging root {staging}')
    try:
        ver = json.load(open(pkg_path, encoding='utf-8')).get('version')
    except Exception as error:
        die(f'unreadable package.json: {error}')
    if ver != '1.12.0':
        die(f'Pi Roam version {ver!r}, expected 1.12.0 (overlay changed? re-check anchors)')

    original = open(main_js, encoding='utf-8').read()
    updated = original
    changed = False
    if MARK in updated:
        if updated.count(MARK) != 1 or updated.count('refreshInstalled(context)') != 1 or 'refreshInstalled(live2)' not in updated:
            die('main.js has a damaged/incomplete hot-apply patch')
    else:
        if updated.count(ANCHOR_VERIFY) != 1:
            die(f'watcher verify anchor count={updated.count(ANCHOR_VERIFY)} (expected 1; Pi Roam/overlay changed?)')
        if updated.count(ANCHOR_APPLY) != 1:
            die(f'apply anchor count={updated.count(ANCHOR_APPLY)} (expected 1; Pi Roam/overlay changed?)')
        updated = updated.replace(ANCHOR_VERIFY, REPLACE_VERIFY, 1).replace(ANCHOR_APPLY, REPLACE_APPLY, 1)
        if updated.count(MARK) != 1 or 'refreshInstalled(context)' not in updated or 'refreshInstalled(live2)' not in updated:
            die('replacement sanity check failed')
        changed = True
    if CLI_MARK in updated:
        if updated.count(CLI_MARK) != 1 or 'pi-roam: the apply failed (see the lines above)' not in updated:
            die('main.js has a damaged/incomplete hot-apply CLI patch')
    else:
        if updated.count(ANCHOR_CLI) != 1:
            die(f'CLI apply anchor count={updated.count(ANCHOR_CLI)} (expected 1; Pi Roam changed?)')
        updated = updated.replace(ANCHOR_CLI, REPLACE_CLI, 1)
        if updated.count(CLI_MARK) != 1 or 'pi-roam: the apply failed (see the lines above)' not in updated:
            die('CLI replacement sanity check failed')
        changed = True
    if changed:
        mode = os.stat(main_js).st_mode
        fd, tmp = tempfile.mkstemp(prefix='main.hot-apply-', suffix='.js', dir=os.path.dirname(main_js))
        os.close(fd)
        try:
            with open(tmp, 'w', encoding='utf-8') as out:
                out.write(updated)
            os.chmod(tmp, mode & 0o7777)
            # node --check resolves package type from the nearest package.json (this dist folder is inside the package).
            chk = subprocess.run([args.node, '--check', tmp], capture_output=True, text=True)
            if chk.returncode != 0:
                die('patched main.js failed node --check: ' + (chk.stderr or chk.stdout)[-1000:])
            os.replace(tmp, main_js)
        finally:
            if os.path.exists(tmp):
                os.unlink(tmp)
        # Final check on the real file path.
        chk = subprocess.run([args.node, '--check', main_js], capture_output=True, text=True)
        if chk.returncode != 0:
            open(main_js, 'w', encoding='utf-8').write(original)
            die('patched main.js failed node --check after replace; restored original: ' + (chk.stderr or chk.stdout)[-1000:])
        action = 'patched'
    else:
        action = 'already-patched'

    cache_dir = os.path.join(staging, 'opt', 'pi-roam-cache', 'facets')
    cache_files = 0
    if os.path.isdir(cache_dir):
        for _root, _dirs, names in os.walk(cache_dir):
            cache_files += len(names)
    summary = {
        'staging_root': staging,
        'main_js': os.path.join('opt', 'pi-roam', 'dist', 'main.js'),
        'action': action,
        'patch_marker': MARK,
        'cli_patch_marker': CLI_MARK,
        'prewarm_marker': PREWARM_MARK in original,
        'prewarm_cache_files': cache_files,
    }
    if args.json:
        print(json.dumps(summary, ensure_ascii=False))
    else:
        print(f"[hot-apply] main.js: {action} (prewarm={'yes' if summary['prewarm_marker'] else 'no'}, cache_files={cache_files})")
    return 0


if __name__ == '__main__':
    sys.exit(main())
