#!/usr/bin/env python3
"""Apply Roam 0.2.1 boot optimizations to a payload staging root (staging-only).

Order: run AFTER boot-perf/apply_prewarm.py and hot-apply/apply_hot_apply.py, BEFORE tar/manifest ledger.
It writes ONLY:
  <staging>/opt/pi-roam/dist/main.js                 (idempotent hooks: base-cache loader + optimized facet cache)
  <staging>/opt/pi-roam-cache/facet-cache-opt.mjs    (optimized FacetCache, same key/format as Chord 1.12.0)
  <staging>/opt/pi-roam-cache/base/{manifest.json,files/...,loader.mjs} (prebuilt web base bundle + verifier)
It never modifies /opt/pi-roam/node_modules nor any host/shared runtime.

The prebuilt web base cache is built in x86_64 PRoot with guest paths identical to Android
(/opt/pi-roam, /opt/pi-roam-cache, cwd /root) and host x64 Node/node_modules. At runtime
the loader verifies a conservative resolution closure under /opt/pi-roam (all input file
contents + regular-file/no-link, ancestor directory entries/types/symlink targets + realpath,
package.json contents, esbuild package.json + lib/main.js, Node version/cwd/NODE_OPTIONS/
execArgv/conditions/platform/prefix/entry, and every prebuilt output's bytes); any mismatch
or error falls back to the original buildBase(). The optimized facet cache preserves Chord's
exact cache key/format and invalidates by input content hash + lstat signature per validation
batch; any error falls back to the original FacetCache import in main.js.
"""
import argparse, hashlib, json, os, shutil, signal, subprocess, sys, tempfile, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(HERE)
DEFAULT_PROOT = os.path.join(REPO, 'android/.cache/dl/proot-x86_64-static')
DEFAULT_NODE = os.environ.get('NODE26') or shutil.which('node') or 'node'
DEFAULT_HOST_NM = os.path.join(REPO, 'native-home/runtime/pi-roam-1.12.0/node_modules')
MARK_BASE = '/* pi-roam-base-cache-v1 */'
MARK_FACET = '/* pi-roam-facet-cache-opt-v1 */'
MARK_IDENTITY = '/* pi-roam-loopback-identity-v1 */'
MARK_PREWARM = 'pi-roam-facet-cache-v1'

def die(msg):
    print('ERROR: ' + msg, file=sys.stderr); sys.exit(1)

def sha256_file(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for b in iter(lambda: f.read(1 << 20), b''):
            h.update(b)
    return h.hexdigest()

def patch_main(main_path, args_node_for_check):
    s = open(main_path, encoding='utf-8').read()
    if MARK_PREWARM not in s:
        die('prewarm hook marker missing in main.js; run boot-perf/apply_prewarm.py first')
    actions = []
    # 1) prebuilt web base cache wrapper around buildBase
    if MARK_BASE not in s:
        old = 'fresh2=()=>buildBase(entry2,this.#platform,this.#prefix,resolved2,context)'
        if s.count(old) != 1:
            die(f'base-cache anchor count={s.count(old)} in main.js (expected 1)')
        new = ('fresh2=async()=>{try{let __bm=await import(REAL_ROOT+"-cache/base/loader.mjs"),'
               '__bc=await __bm.loadBase({entry:entry2,platform:this.#platform,prefix:this.#prefix,resolution:resolved2});'
               'if(__bc!==void 0)return __bc}catch(__e){if(process.env.PI_ROAM_BASE_CACHE_DEBUG==="1")'
               'console.error("pi-roam: base cache off: "+String(__e&&__e.message||__e))}'
               'return buildBase(entry2,this.#platform,this.#prefix,resolved2,context)}' + MARK_BASE)
        s = s.replace(old, new, 1); actions.append('base-cache')
    # 2) optimized facet cache module (fallback to original Chord import)
    if MARK_FACET not in s:
        old = 'const {FacetCache}=await import("@earendil-works/chord/plugins");'
        if s.count(old) != 1:
            die(f'facet-cache anchor count={s.count(old)} in main.js (expected 1)')
        new = ('let __fc;try{__fc=await import(REAL_ROOT+"-cache/facet-cache-opt.mjs")}catch(__e){'
               'if(process.env.PI_ROAM_BASE_CACHE_DEBUG==="1")console.error("pi-roam: opt facet cache off: "+'
               'String(__e&&__e.message||__e))}const {FacetCache}=__fc??await import("@earendil-works/chord/plugins");'
               + MARK_FACET)
        s = s.replace(old, new, 1); actions.append('facet-opt')
    # 3) loopback WebView asset requests skip Brotli (remote/relayed clients keep compression)
    if MARK_IDENTITY not in s:
        old = 'serve2=async request2=>building.file(request2.path,request2.headers.get("accept-encoding"))'
        if s.count(old) != 1:
            die(f'loopback-identity anchor count={s.count(old)} in main.js (expected 1)')
        new = ('serve2=async request2=>building.file(request2.path,'
               'request2.provenance?.kind==="local"?null:request2.headers.get("accept-encoding"))' + MARK_IDENTITY)
        s = s.replace(old, new, 1); actions.append('loopback-identity')
    if actions:
        tmp = main_path + '.opt-check.mjs'
        open(tmp, 'w', encoding='utf-8').write(s)
        chk = subprocess.run([args_node_for_check, '--check', tmp], capture_output=True, text=True)
        if chk.returncode != 0:
            os.remove(tmp); die('patched main.js failed node --check: ' + chk.stderr[-500:])
        os.replace(tmp, main_path)
    else:
        chk = subprocess.run([args_node_for_check, '--check', main_path], capture_output=True, text=True)
        if chk.returncode != 0:
            die('main.js failed node --check: ' + chk.stderr[-500:])
    return actions

def run(cmd, env=None, cwd=None, timeout=180, capture=True):
    return subprocess.run(cmd, env=env, cwd=cwd, timeout=timeout,
                          stdout=subprocess.PIPE if capture else None,
                          stderr=subprocess.STDOUT if capture else None,
                          text=True if capture else None)

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--staging-root', required=True, help='payload staging root (contains opt/pi-roam, opt/pi-roam-cache)')
    ap.add_argument('--summary-out', default=None, help='write JSON summary (files for piUpdate plan + hashes)')
    ap.add_argument('--proot', default=DEFAULT_PROOT)
    ap.add_argument('--node', default=DEFAULT_NODE)
    ap.add_argument('--host-node-modules', default=DEFAULT_HOST_NM,
                    help='host x64 @earendil-works/pi-roam/node_modules used only to run the builder under PRoot')
    ap.add_argument('--timeout', type=int, default=240)
    args = ap.parse_args()
    args.node = os.path.realpath(shutil.which(args.node) or args.node)
    st = os.path.abspath(args.staging_root)
    if st in ('/', '/opt', '/opt/pi-roam', '/opt/pi-roam-cache'):
        die('refusing unsafe staging root: ' + st)
    pi_root = os.path.join(st, 'opt/pi-roam')
    cache_root = os.path.join(st, 'opt/pi-roam-cache')
    cache_base = os.path.join(cache_root, 'base')
    main_path = os.path.join(pi_root, 'dist/main.js')
    if not os.path.isfile(os.path.join(pi_root, 'package.json')):
        die(f'no Pi Roam at {pi_root}')
    ver = json.load(open(os.path.join(pi_root, 'package.json')))['version']
    if ver != '1.12.0':
        die(f'Pi Roam version {ver}, expected 1.12.0')
    if not os.path.isfile(os.path.join(cache_root, 'facets')) and not os.path.isdir(os.path.join(cache_root, 'facets')):
        die(f'missing prewarmed facet cache dir: {cache_root}/facets (run apply_prewarm.py first)')
    if not any(os.path.isfile(os.path.join(r, f)) for r, _, fs in os.walk(os.path.join(cache_root, 'facets')) for f in fs):
        die('prewarmed facet cache is empty')
    if not os.path.isfile(args.proot):
        die('proot missing: ' + args.proot)
    node_dir = os.path.dirname(args.node)
    node_modules = os.path.realpath(args.host_node_modules)
    if not os.path.isdir(node_modules):
        die('host x64 node_modules missing: ' + node_modules)

    main_before = sha256_file(main_path)
    actions = patch_main(main_path, args.node)
    main_after = sha256_file(main_path)
    print(f'[opt] main.js: {",".join(actions) if actions else "already-patched"}')

    # build prebuilt base into a fresh cache/base directory via isolated x64 PRoot
    tmp = tempfile.mkdtemp(prefix='rb-opt-')
    try:
        for d in ['home', 'tmp', 'proot-tmp']:
            os.makedirs(os.path.join(tmp, d), exist_ok=True)
        shutil.copy2(os.path.join(HERE, 'base_builder.mjs'), os.path.join(tmp, 'tmp/base_builder.mjs'))
        proot_cmd = [args.proot, '-0', '--link2symlink', '--kill-on-exit', '-r', '/',
                     '-b', f'{pi_root}:/opt/pi-roam',
                     '-b', f'{node_modules}:/opt/pi-roam/node_modules',
                     '-b', f'{cache_root}:/opt/pi-roam-cache',
                     '-b', f'{node_dir}:/opt/node/bin',
                     '-b', os.path.join(tmp, 'home') + ':/root',
                     '-b', os.path.join(tmp, 'tmp') + ':/tmp',
                     '-b', os.path.join(tmp, 'proot-tmp') + ':/tmp/proot-tmp',
                     '-w', '/root', '/usr/bin/env', '-i',
                     'HOME=/root',
                     'PATH=/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin',
                     'TERM=dumb', 'LANG=C.UTF-8', 'LC_ALL=C.UTF-8', 'USER=root', 'LOGNAME=root',
                     'TMPDIR=/tmp',
                     'XDG_CONFIG_HOME=/root/.config', 'XDG_DATA_HOME=/root/.local/share',
                     'XDG_STATE_HOME=/root/.local/state', 'XDG_CACHE_HOME=/root/.cache',
                     'PROOT_TMP_DIR=/tmp/proot-tmp',
                     '/opt/node/bin/node', '/tmp/base_builder.mjs']
        t_build = time.monotonic()
        p = run(proot_cmd, timeout=args.timeout)
        build_ms = round((time.monotonic() - t_build) * 1000, 1)
        if p.returncode != 0:
            print(p.stdout[-4000:], file=sys.stderr)
            die(f'base builder failed (rc={p.returncode})')
        lines = [l for l in p.stdout.splitlines() if l.strip().startswith('{')]
        if not lines:
            die('base builder produced no summary: ' + p.stdout[-1000:])
        summary = json.loads(lines[-1])

        # install runtime modules after builder (builder resets cache/base)
        os.makedirs(cache_base, exist_ok=True)
        shutil.copy2(os.path.join(HERE, 'base_loader.mjs'), os.path.join(cache_base, 'loader.mjs'))
        os.makedirs(cache_root, exist_ok=True)
        shutil.copy2(os.path.join(HERE, 'facet_cache_opt.mjs'), os.path.join(cache_root, 'facet-cache-opt.mjs'))

        # sanity check manifest paths and files
        manifest_path = os.path.join(cache_base, 'manifest.json')
        manifest = json.load(open(manifest_path, encoding='utf-8'))
        for path, _ in manifest['inputs']:
            if not path.startswith('/opt/pi-roam/'):
                die('base manifest input outside /opt/pi-roam: ' + path)
        for path, _, _ in manifest['dirs']:
            if not (path == '/opt/pi-roam' or path.startswith('/opt/pi-roam/')):
                die('base manifest dir outside /opt/pi-roam: ' + path)
        out_files = manifest['outputs']
        if not out_files or len(out_files) != summary.get('outputs'):
            die('base manifest outputs mismatch')
        total_cache_bytes = 0
        for path, mime, rel, size, h in out_files:
            fp = os.path.join(cache_base, 'files', rel)
            if not os.path.isfile(fp) or os.path.getsize(fp) != size or sha256_file(fp) != h:
                die('prebuilt output missing/mismatch: ' + rel)
            total_cache_bytes += size

        # verify loader validation hits. If staging has its own node_modules (device tree), validate against
        # that real tree (no host node_modules bind) so arm64 payload layout is checked; else use host bind.
        probe = ("const m=await import('/opt/pi-roam-cache/base/loader.mjs');"
                 "const r=await m.loadBase({entry:'/opt/pi-roam/dist/src/web/page.js',platform:'browser',"
                 "prefix:'/_chord/web/',resolution:{conditions:[]}});"
                 "console.log('PROBE '+JSON.stringify({hit:r!==undefined,hash:r?.hash,files:r?.files?.size}));")
        open(os.path.join(tmp, 'tmp/probe.mjs'), 'w').write(probe)
        # probe cwd /root and same env as server; map staging cache+pi; bind node_modules only if staging lacks it
        probe_cmd = [args.proot, '-0', '--link2symlink', '--kill-on-exit', '-r', '/',
                     '-b', f'{pi_root}:/opt/pi-roam']
        has_staging_nm = os.path.isdir(os.path.join(pi_root, 'node_modules', 'esbuild'))
        if not has_staging_nm:
            probe_cmd += ['-b', f'{node_modules}:/opt/pi-roam/node_modules']
        probe_cmd += ['-b', f'{cache_root}:/opt/pi-roam-cache',
                     '-b', f'{node_dir}:/opt/node/bin',
                     '-b', os.path.join(tmp, 'home') + ':/root',
                     '-b', os.path.join(tmp, 'tmp') + ':/tmp',
                     '-b', os.path.join(tmp, 'proot-tmp') + ':/tmp/proot-tmp',
                     '-w', '/root', '/usr/bin/env', '-i',
                     'HOME=/root',
                     'PATH=/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin',
                     'TERM=dumb', 'LANG=C.UTF-8', 'LC_ALL=C.UTF-8', 'USER=root', 'LOGNAME=root',
                     'TMPDIR=/tmp',
                     'XDG_CONFIG_HOME=/root/.config', 'XDG_DATA_HOME=/root/.local/share',
                     'XDG_STATE_HOME=/root/.local/state', 'XDG_CACHE_HOME=/root/.cache',
                     'PROOT_TMP_DIR=/tmp/proot-tmp', 'PI_ROAM_BASE_CACHE_DEBUG=1',
                     '/opt/node/bin/node', '/tmp/probe.mjs']
        pp = run(probe_cmd, timeout=args.timeout)
        if pp.returncode != 0 or 'PROBE {"hit":true' not in pp.stdout:
            print(pp.stdout[-3000:], file=sys.stderr)
            die('prebuilt base cache did not validate in guest layout')
        mval = None
        for l in pp.stdout.splitlines():
            if l.startswith('PROBE '):
                mval = json.loads(l[6:])
        if not mval or mval.get('hit') is not True or mval.get('hash') != manifest['base']['hash']:
            die('prebuilt base validation probe failed: ' + json.dumps(mval))
        m = None
        import re
        mm = re.search(r'validate_ms=(\d+)', pp.stdout)
        if mm: m = int(mm.group(1))

        # file list for the payload updater's piUpdate plan: ONLY files added/changed by apply_opt
        # beyond the prewarm/hot-apply ledger:
        #   - opt/pi-roam-cache/facet-cache-opt.mjs
        #   - opt/pi-roam-cache/base/{manifest.json,loader.mjs,files/**}
        # Excludes opt/pi-roam/dist/main.js (already in finalOverlayFiles after ledger record) and
        # opt/pi-roam-cache/facets/** (already in prewarm.cacheEntries), so appending this list to
        # piUpdate produces no duplicate paths.
        files = []
        def add_file(relpath):
            fp = os.path.join(st, relpath)
            files.append({'path': relpath, 'bytes': os.path.getsize(fp), 'sha256': sha256_file(fp)})
        add_file('opt/pi-roam-cache/facet-cache-opt.mjs')
        for r, ds, fs in os.walk(cache_base):
            ds.sort(); fs.sort()
            for f in fs:
                fp = os.path.join(r, f)
                rel = os.path.relpath(fp, st)
                add_file(rel)
        files.sort(key=lambda x: x['path'])
        summary_out = {
            'schema': 1,
            'applied': True,
            'mainJsSourceSha256': main_before,
            'mainJsFinalSha256': main_after,
            'scriptSha256': sha256_file(os.path.abspath(__file__)),
            'mainJs': {'sourceSha256': main_before, 'finalSha256': main_after,
                       'markers': {'prewarm': MARK_PREWARM in open(main_path, encoding='utf-8').read(),
                                   'baseCache': MARK_BASE in open(main_path, encoding='utf-8').read(),
                                   'facetOpt': MARK_FACET in open(main_path, encoding='utf-8').read(),
                                   'loopbackIdentity': MARK_IDENTITY in open(main_path, encoding='utf-8').read()}},
            'base': {
                'cacheDir': 'opt/pi-roam-cache/base',
                'baseHash': manifest['base']['hash'],
                'script': manifest['base']['script'],
                'style': manifest['base'].get('style'),
                'outputs': len(manifest['outputs']),
                'outputBytes': total_cache_bytes,
                'inputs': len(manifest['inputs']),
                'dirs': len(manifest['dirs']),
                'packageJsons': len(manifest['packageJsons']),
                'manifestSha256': sha256_file(manifest_path),
                'buildMs': build_ms,
                'validationMs': m,
                'validationHit': True,
                'validatedAgainst': 'staging-node_modules' if has_staging_nm else 'host-node_modules-bind',
            },
            'facetOpt': {'module': 'opt/pi-roam-cache/facet-cache-opt.mjs',
                         'sha256': sha256_file(os.path.join(cache_root, 'facet-cache-opt.mjs'))},
            'files': files,
            'fileCount': len(files),
            'totalBytes': sum(f['bytes'] for f in files),
        }
        if args.summary_out:
            os.makedirs(os.path.dirname(os.path.abspath(args.summary_out)), exist_ok=True)
            open(args.summary_out, 'w').write(json.dumps(summary_out, ensure_ascii=False, indent=1))
        out = {k: v for k, v in summary_out.items() if k != 'files'}
        print(json.dumps(out, ensure_ascii=False))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

if __name__ == '__main__':
    main()
