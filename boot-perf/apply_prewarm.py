#!/usr/bin/env python3
"""Apply production facet-cache hook to a payload staging root and prewarm it.

Usage:
  python3 apply_prewarm.py --staging-root /path/to/rootfs_staging

The staging root is the final payload directory (has opt/pi-roam after base +
0.2.x overlay; e.g. whatever build_payload.sh is about to tar). It modifies:
  <staging>/opt/pi-roam/dist/main.js   (idempotent one-anchor patch)
and writes prebuilt facets to:
  <staging>/opt/pi-roam-cache/facets/
using x86_64 host Node + host @earendil-works/pi-roam node_modules inside
x86_64 PRoot mapped at guest /opt/pi-roam (so cache keys/paths equal Android's
/opt/pi-roam; never touches the host's global /opt/pi-roam).
"""
import argparse, json, os, shutil, signal, socket, subprocess, sys, tempfile, time, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(HERE)
ANCHOR = '...options.facetCache===void 0?{}:{cache:options.facetCache},'
HOOK = ('...options.facetCache!==void 0?{cache:options.facetCache}:'
        'await (async()=>{try{'
        'if(process.env.PI_ROAM_FACET_CACHE==="0")return{};'
        'const {FacetCache}=await import("@earendil-works/chord/plugins");'
        'return{cache:new FacetCache({dir:REAL_ROOT+"-cache/facets",under:[REAL_ROOT]})}'
        '}catch(error){console.error("pi-roam: facet cache off: "+String(error&&error.message||error));return{}}})(),')
MARK = '/* pi-roam-facet-cache-v1 */'

def die(msg):
    print('ERROR: ' + msg, file=sys.stderr); sys.exit(1)

def patch_main(pi_root, node):
    main = os.path.join(pi_root, 'dist', 'main.js')
    s = open(main, encoding='utf-8').read()
    if MARK in s:
        return 'already-patched'
    if s.count(ANCHOR) != 1:
        die(f'facet-cache anchor count={s.count(ANCHOR)} in {main} (expected 1; final overlay changed runtime?)')
    s2 = s.replace(ANCHOR, HOOK.replace('...options.facetCache!==', '...options.facetCache!==', 1) + MARK, 1)
    # sanity: must have REAL_ROOT and dynamic import
    assert 'REAL_ROOT+"-cache/facets"' in s2
    tmp = main + '.tmp'
    open(tmp, 'w', encoding='utf-8').write(s2)
    os.replace(tmp, main)
    chk = subprocess.run([node, '--check', main], capture_output=True, text=True)
    if chk.returncode != 0:
        die('patched main.js failed node --check: ' + chk.stderr[-500:])
    return 'patched'

def free_port():
    s = socket.socket(); s.bind(('127.0.0.1', 0)); p = s.getsockname()[1]; s.close(); return p

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--staging-root', required=True, help='payload staging root with opt/pi-roam')
    ap.add_argument('--proot', default=os.path.join(REPO, 'android/.cache/dl/proot-x86_64-static'))
    ap.add_argument('--node', default=os.environ.get('NODE26') or shutil.which('node') or 'node')
    ap.add_argument('--host-node-modules', default=os.path.join(REPO, 'native-home/runtime/pi-roam-1.12.0/node_modules'))
    ap.add_argument('--timeout', type=int, default=240)
    ap.add_argument('--keep-data', action='store_true')
    args = ap.parse_args()
    resolved = shutil.which(args.node) or args.node
    args.node = os.path.realpath(resolved)
    st = os.path.abspath(args.staging_root)
    pi_root = os.path.join(st, 'opt/pi-roam')
    cache_root = os.path.join(st, 'opt/pi-roam-cache')
    cache_dir = os.path.join(cache_root, 'facets')
    if not os.path.isfile(os.path.join(pi_root, 'package.json')):
        die(f'no Pi Roam at {pi_root}')
    ver = json.load(open(os.path.join(pi_root, 'package.json')))['version']
    if ver != '1.12.0':
        die(f'Pi Roam version {ver}, expected 1.12.0')
    if not os.path.isfile(args.proot):
        die(f'proot missing: {args.proot}')
    node_modules = os.path.realpath(args.host_node_modules)
    if not os.path.isdir(node_modules):
        die(f'host x64 node_modules missing: {node_modules}')
    action = patch_main(pi_root, args.node)
    print(f'[prewarm] main.js: {action}')
    os.makedirs(cache_dir, exist_ok=True)
    # remove stale entries only if not previously prewarmed? keep incremental; but for exact build fresh is better
    for name in os.listdir(cache_dir):
        p = os.path.join(cache_dir, name)
        shutil.rmtree(p) if os.path.isdir(p) else os.remove(p)

    tmp = tempfile.mkdtemp(prefix='rb-prewarm-')
    log = os.path.join(tmp, 'boot.log')
    port = free_port()
    env = {
        'PATH': '/usr/bin:/bin', 'HOME': os.path.join(tmp, 'home'), 'TMPDIR': os.path.join(tmp, 'tmp'),
        'XDG_CONFIG_HOME': os.path.join(tmp, 'config'), 'XDG_DATA_HOME': os.path.join(tmp, 'data'),
        'XDG_STATE_HOME': os.path.join(tmp, 'state'), 'XDG_CACHE_HOME': os.path.join(tmp, 'cache'),
        'TERM': 'dumb', 'LANG': 'C.UTF-8', 'PROOT_TMP_DIR': os.path.join(tmp, 'proot-tmp'),
    }
    for d in ['home','tmp','config','data','state','cache','proot-tmp','pi-data']:
        os.makedirs(os.path.join(tmp, d), exist_ok=True)
    cmd = [args.proot, '-0', '-r', '/',
           '-b', pi_root + ':/opt/pi-roam',
           '-b', node_modules + ':/opt/pi-roam/node_modules',
           '-b', cache_root + ':/opt/pi-roam-cache',
           '-b', os.path.dirname(args.node) + ':/opt/node/bin',
           '-w', '/',
           args.node,
           '/opt/pi-roam/dist/pi-roam.js', '--dir', os.path.join(tmp, 'pi-data'), '--port', str(port), 'server']
    t0 = time.monotonic()
    lf = open(log, 'wb')
    proc = subprocess.Popen(cmd, env=env, stdout=lf, stderr=subprocess.STDOUT, start_new_session=True)
    listen_ms = root_ms = None
    code = None
    try:
        while time.monotonic() - t0 < args.timeout:
            if proc.poll() is not None:
                break
            if listen_ms is None:
                s = socket.socket(); s.settimeout(0.02)
                try:
                    s.connect(('127.0.0.1', port)); listen_ms = (time.monotonic() - t0) * 1000
                except OSError:
                    pass
                s.close()
            if listen_ms is not None:
                try:
                    with urllib.request.urlopen(f'http://127.0.0.1:{port}/', timeout=20) as r:
                        body = r.read(); code = r.status
                    root_ms = (time.monotonic() - t0) * 1000
                    break
                except Exception:
                    pass
            time.sleep(0.02)
    finally:
        try: os.killpg(proc.pid, signal.SIGTERM)
        except Exception: pass
        time.sleep(0.3)
        try: os.killpg(proc.pid, signal.SIGKILL)
        except Exception: pass
        lf.close()
    if code != 200:
        print(open(log, errors='replace').read()[-2000:], file=sys.stderr)
        if not args.keep_data: shutil.rmtree(tmp, ignore_errors=True)
        die(f'prewarm boot failed (code={code}, listen_ms={listen_ms}, root_ms={root_ms})')
    # scan result
    files = []
    total = 0
    for root, _, names in os.walk(cache_dir):
        for n in names:
            p = os.path.join(root, n); sz = os.path.getsize(p); total += sz
            files.append((os.path.relpath(p, cache_dir), sz))
    bad = []
    forbidden = [b'/tmp/', b'reb-prewarm', REPO.encode(), args.node.encode(),
                 b'/_pi-roam/sign-in/owner', b'owner/#']
    for rel, _ in files:
        data = open(os.path.join(cache_dir, rel), 'rb').read()
        if any(marker in data for marker in forbidden):
            bad.append(rel)
    summary = {
        'staging_root': st, 'main_js': action, 'cache_dir': 'opt/pi-roam-cache/facets',
        'cache_files': len(files), 'cache_bytes': total,
        'prewarm_listen_ms': round(listen_ms or -1, 1), 'prewarm_root_ms': round(root_ms or -1, 1),
        'prewarm_wall_ms': round((time.monotonic() - t0) * 1000, 1),
        'suspicious_cache_files': bad,
    }
    print(json.dumps(summary, ensure_ascii=False))
    # verify cache entries JSON and inputs stay in /opt/pi-roam (no temp paths)
    inputs_bad = set()
    for rel, _ in files:
        try:
            d = json.load(open(os.path.join(cache_dir, rel)))
            for inp in d.get('inputs', []):
                f = inp.get('file', '')
                if not f.startswith('/opt/pi-roam/'):
                    inputs_bad.add(f)
        except Exception as e:
            inputs_bad.add('unreadable:' + rel)
    if inputs_bad:
        print('ERROR: cache inputs outside /opt/pi-roam: ' + str(sorted(inputs_bad)[:5]), file=sys.stderr)
        summary['bad_inputs'] = len(inputs_bad)
        print(json.dumps(summary))
        if not args.keep_data: shutil.rmtree(tmp, ignore_errors=True)
        sys.exit(3)
    if bad:
        print('ERROR: suspicious strings in cache: ' + str(bad[:5]), file=sys.stderr)
        if not args.keep_data: shutil.rmtree(tmp, ignore_errors=True)
        sys.exit(4)
    if not args.keep_data:
        shutil.rmtree(tmp, ignore_errors=True)
    if len(files) == 0:
        die('prewarm produced 0 cache entries (check FacetCache eligibility/path match)')
    return 0

if __name__ == '__main__':
    sys.exit(main())
